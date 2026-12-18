/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class KompileCredentialResolverTest {

    @Test
    void resolvesV2ActiveAndNamedApiKeyAndEnvTakesPrecedence(@TempDir Path tempDir) throws Exception {
        Path auth = tempDir.resolve("auth.json");
        Files.writeString(auth, """
                {
                  "version": 2,
                  "providers": {
                    "anthropic": {
                      "active": "prof-a",
                      "credentials": {
                        "prof-a": {"type": "api_key", "key": "sk-ant-active"},
                        "prof-b": {"type": "api_key", "key": "sk-ant-named"}
                      }
                    },
                    "openai": {
                      "active": "oa-1",
                      "credentials": {
                        "oa-1": {"type": "oauth", "access": "tok-oauth", "refresh": "ref", "expires": 9999999999999}
                      }
                    }
                  }
                }
                """, StandardCharsets.UTF_8);

        // Env var wins when set.
        var envFirst = KompileCredentialResolver.resolve(
                "anthropic", "ANTHROPIC_API_KEY", "sk-from-env", auth, null, false);
        assertTrue(envFirst.isPresent());
        assertEquals("sk-from-env", envFirst.get().secret());
        assertEquals("env:ANTHROPIC_API_KEY", envFirst.get().source());

        // Active v2 api_key resolved when env is blank.
        var active = KompileCredentialResolver.resolve(
                "anthropic", "ANTHROPIC_API_KEY", "", auth, null, false);
        assertTrue(active.isPresent());
        assertEquals("sk-ant-active", active.get().secret());
        assertEquals("kompile-auth:anthropic/prof-a", active.get().source());

        // Named profile works.
        var named = KompileCredentialResolver.resolve(
                "anthropic", "ANTHROPIC_API_KEY", null, auth, "prof-b", false);
        assertTrue(named.isPresent());
        assertEquals("sk-ant-named", named.get().secret());

        // OAuth rejected when allowOauth=false, accepted when allowOauth=true.
        assertEquals(Optional.empty(), KompileCredentialResolver.resolve(
                "openai", "OPENAI_API_KEY", null, auth, null, false));
        var oauth = KompileCredentialResolver.resolve(
                "openai", "OPENAI_API_KEY", null, auth, null, true);
        assertTrue(oauth.isPresent());
        assertEquals("tok-oauth", oauth.get().secret());
    }

    @Test
    void resolvesLegacyV1AuthJson(@TempDir Path tempDir) throws Exception {
        Path auth = tempDir.resolve("auth.json");
        Files.writeString(auth, """
                {"anthropic": {"type": "api_key", "key": "sk-legacy"}}
                """, StandardCharsets.UTF_8);

        var res = KompileCredentialResolver.resolve("anthropic", "ANTHROPIC_API_KEY", null, auth, null, false);
        assertTrue(res.isPresent());
        assertEquals("sk-legacy", res.get().secret());
    }

    @Test
    void kompileAcpJudgeBuildsSubscriptionAccountArgs() {
        var client = new JudgeLlm.KompileAcpClient(
                "kompile", "openai", "gpt-5.3-codex", "oauth", "kompile-3", "high", null);
        assertEquals(
                java.util.List.of(
                        "acp",
                        "--provider", "openai",
                        "--auth", "oauth",
                        "--credential", "kompile-3",
                        "--model", "gpt-5.3-codex",
                        "--effort", "high",
                        "--no-client-fs",
                        "--no-client-terminal"),
                client.buildAcpArgs());
        client.close();
    }
}
