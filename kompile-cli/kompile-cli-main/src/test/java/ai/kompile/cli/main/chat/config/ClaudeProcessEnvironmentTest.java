/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaudeProcessEnvironmentTest {

    @TempDir
    Path tempDir;

    @Test
    void setsDefaultKompileEntrypointAndOverwritesInheritedValue() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("CLAUDE_CODE_OAUTH_TOKEN", "setup-tok");
        env.put("CLAUDE_CODE_ENTRYPOINT", "sdk-ts");

        ClaudeProcessEnvironment.apply(env, tempDir.resolve("cfg"), tempDir.resolve("work"),
                tempDir.resolve("managed-settings.json"));

        assertEquals(ClaudeProcessEnvironment.DEFAULT_ENTRYPOINT, env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));
        assertEquals("/usr/bin", env.get("PATH"));
        assertEquals("setup-tok", env.get("CLAUDE_CODE_OAUTH_TOKEN"));
    }

    @Test
    void overwritesMixedCaseInheritedEntrypointWithoutLeavingDuplicates() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("Claude_Code_Entrypoint", "claude-desktop");

        ClaudeProcessEnvironment.apply(env, tempDir.resolve("cfg"), tempDir.resolve("work"),
                tempDir.resolve("managed-settings.json"));

        assertEquals(1, env.size());
        assertEquals(ClaudeProcessEnvironment.DEFAULT_ENTRYPOINT, env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));
    }

    @Test
    void scrubsAllAmbientClaudeHostSessionVariables() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("CLAUDE_CONFIG_DIR", "/custom/claude");
        env.put("CLAUDE_CODE_OAUTH_TOKEN", "tok-123");
        for (String name : ClaudeProcessEnvironment.HOST_SESSION_VARIABLES) {
            env.put(name, "parent-value");
        }
        env.put("claudecode", "lowercase-parent");

        ClaudeProcessEnvironment.apply(env, tempDir.resolve("cfg"), tempDir.resolve("work"),
                tempDir.resolve("managed-settings.json"));

        for (String name : ClaudeProcessEnvironment.HOST_SESSION_VARIABLES) {
            assertFalse(env.containsKey(name), "host session variable should be scrubbed: " + name);
        }
        assertFalse(env.containsKey("claudecode"));
        assertEquals("/usr/bin", env.get("PATH"));
        assertEquals("/custom/claude", env.get("CLAUDE_CONFIG_DIR"));
        assertEquals("tok-123", env.get("CLAUDE_CODE_OAUTH_TOKEN"));
        assertEquals(ClaudeProcessEnvironment.DEFAULT_ENTRYPOINT, env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));
    }

    @Test
    void respectsSettingsJsonEntrypointPrecedence() throws Exception {
        Path configDir = Files.createDirectories(tempDir.resolve("user-claude"));
        Path workDir = Files.createDirectories(tempDir.resolve("project"));
        Path projectClaude = Files.createDirectories(workDir.resolve(".claude"));
        Path managed = tempDir.resolve("managed-settings.json");

        Files.writeString(configDir.resolve("settings.json"),
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"user-default\"}}", StandardCharsets.UTF_8);
        Map<String, String> env = new LinkedHashMap<>();
        ClaudeProcessEnvironment.apply(env, configDir, workDir, managed);
        assertEquals("user-default", env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));

        Files.writeString(configDir.resolve("settings.local.json"),
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"user-local\"}}", StandardCharsets.UTF_8);
        ClaudeProcessEnvironment.apply(env, configDir, workDir, managed);
        assertEquals("user-local", env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));

        Files.writeString(projectClaude.resolve("settings.json"),
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"project-shared\"}}", StandardCharsets.UTF_8);
        ClaudeProcessEnvironment.apply(env, configDir, workDir, managed);
        assertEquals("project-shared", env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));

        Files.writeString(projectClaude.resolve("settings.local.json"),
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"project-local\"}}", StandardCharsets.UTF_8);
        ClaudeProcessEnvironment.apply(env, configDir, workDir, managed);
        assertEquals("project-local", env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));

        Files.writeString(managed,
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"enterprise-managed\"}}", StandardCharsets.UTF_8);
        ClaudeProcessEnvironment.apply(env, configDir, workDir, managed);
        assertEquals("enterprise-managed", env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));
    }

    @Test
    void ignoresBlankOrMalformedSettingsAndFallsBackToDefault() throws Exception {
        Path configDir = Files.createDirectories(tempDir.resolve("bad-claude"));
        Path workDir = Files.createDirectories(tempDir.resolve("bad-project"));
        Files.writeString(configDir.resolve("settings.json"), "{ not valid json", StandardCharsets.UTF_8);
        Files.writeString(configDir.resolve("settings.local.json"),
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"   \"}}", StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        ClaudeProcessEnvironment.apply(env, configDir, workDir, tempDir.resolve("missing-managed.json"));

        assertEquals(ClaudeProcessEnvironment.DEFAULT_ENTRYPOINT, env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));
    }

    @Test
    void resolvesConfigDirFromClaudeConfigDirEnv() throws Exception {
        Path customConfig = Files.createDirectories(tempDir.resolve("custom-claude-home"));
        Files.writeString(customConfig.resolve("settings.json"),
                "{\"env\":{\"CLAUDE_CODE_ENTRYPOINT\":\"from-custom-dir\"}}", StandardCharsets.UTF_8);

        Map<String, String> env = new LinkedHashMap<>();
        env.put("CLAUDE_CONFIG_DIR", customConfig.toString());

        ClaudeProcessEnvironment.apply(env, tempDir.resolve("empty-work"));

        assertEquals("from-custom-dir", env.get(ClaudeProcessEnvironment.ENTRYPOINT_ENV));
    }

    @Test
    void classifiesLegacyAndKompileEntrypointsAsHeadless() {
        assertTrue(ClaudeProcessEnvironment.isHeadlessEntrypoint("sdk-cli"));
        assertTrue(ClaudeProcessEnvironment.isHeadlessEntrypoint(ClaudeProcessEnvironment.DEFAULT_ENTRYPOINT));
        assertFalse(ClaudeProcessEnvironment.isHeadlessEntrypoint("cli"));
        assertFalse(ClaudeProcessEnvironment.isHeadlessEntrypoint(null));
    }
}
