/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Environment hygiene and attribution for Claude Code subprocesses launched by Kompile.
 *
 * <p>Two problems addressed here (matching T3 Code PR #28410 / {@code anthropics/claude-code#97074}):
 * <ol>
 *   <li>Headless {@code claude -p} defaults to {@code CLAUDE_CODE_ENTRYPOINT=sdk-cli}, which
 *       Anthropic's 5-hour quota meter charges at a higher rate than non-{@code sdk-*} entrypoints.
 *       Kompile identifies its launches with {@link #DEFAULT_ENTRYPOINT} while still honoring an
 *       explicit {@code env.CLAUDE_CODE_ENTRYPOINT} configured in Claude's own settings files
 *       (Claude Code reads {@code CLAUDE_CODE_ENTRYPOINT} from the process environment before
 *       applying its settings {@code env} block, so Kompile applies that settings override itself).</li>
 *   <li>When Kompile runs from inside an outer Claude Code session, the ambient environment
 *       contains host session variables ({@link #HOST_SESSION_VARIABLES}) that would attach the
 *       spawned child to the parent's session id, messaging socket, or effort setting. Those are
 *       scrubbed before launch.</li>
 * </ol>
 */
public final class ClaudeProcessEnvironment {

    /** Environment variable Claude Code reads for its client attribution ({@code cc_entrypoint}). */
    public static final String ENTRYPOINT_ENV = "CLAUDE_CODE_ENTRYPOINT";
    /** Self-identifying entrypoint Kompile stamps on Claude Code processes it launches. */
    public static final String DEFAULT_ENTRYPOINT = "kompile";
    /** Claude Code's built-in default entrypoint for headless {@code claude -p} launches. */
    public static final String SDK_CLI_ENTRYPOINT = "sdk-cli";

    /**
     * Variables an enclosing Claude Code session exports to its children. Inheriting them makes a
     * newly launched {@code claude} process behave as part of that outer session.
     */
    public static final List<String> HOST_SESSION_VARIABLES = List.of(
            "CLAUDECODE",
            "CLAUDE_CODE_SESSION_ID",
            "CLAUDE_CODE_HOST_SESSION_ID",
            "CLAUDE_CODE_CHILD_SESSION",
            "CLAUDE_CODE_SESSION_ATTENDED",
            "CLAUDE_CODE_MESSAGING_SOCKET",
            "CLAUDE_CODE_MESSAGING_TOKEN",
            "CLAUDE_CODE_EXECPATH",
            "CLAUDE_CODE_DESKTOP_APP_VERSION",
            "CLAUDE_EFFORT",
            "CLAUDE_PID",
            "CLAUDE_AGENT_SDK_VERSION");

    private static final Set<String> HOST_SESSION_LOWER = Set.of(
            "claudecode",
            "claude_code_session_id",
            "claude_code_host_session_id",
            "claude_code_child_session",
            "claude_code_session_attended",
            "claude_code_messaging_socket",
            "claude_code_messaging_token",
            "claude_code_execpath",
            "claude_code_desktop_app_version",
            "claude_effort",
            "claude_pid",
            "claude_agent_sdk_version");

    private static final String ENTRYPOINT_LOWER = ENTRYPOINT_ENV.toLowerCase(Locale.ROOT);
    private static final String CONFIG_DIR_LOWER = "claude_config_dir";

    private static final ObjectMapper LENIENT_MAPPER = JsonUtils.standardMapper().copy()
            .configure(JsonReadFeature.ALLOW_JAVA_COMMENTS.mappedFeature(), true)
            .configure(JsonReadFeature.ALLOW_TRAILING_COMMA.mappedFeature(), true);

    private ClaudeProcessEnvironment() {
    }

    /** Fluent overload for {@link ProcessBuilder} chains. */
    public static ProcessBuilder apply(ProcessBuilder builder, Path workingDirectory) {
        if (builder != null) {
            apply(builder.environment(), workingDirectory);
        }
        return builder;
    }

    /**
     * Scrubs ambient Claude host-session variables and sets {@link #ENTRYPOINT_ENV} to
     * {@link #DEFAULT_ENTRYPOINT}, honoring any non-blank {@code env.CLAUDE_CODE_ENTRYPOINT}
     * configured in Claude's user, project, or managed settings files.
     */
    public static void apply(Map<String, String> env, Path workingDirectory) {
        if (env == null) return;
        apply(env, resolveConfigDir(env), workingDirectory, defaultManagedSettingsPath());
    }

    /** Testable overload with explicit config directory and managed-settings path. */
    static void apply(Map<String, String> env, Path configDir, Path workingDirectory, Path managedSettings) {
        if (env == null) return;
        env.keySet().removeIf(key -> {
            if (key == null) return false;
            String lower = key.toLowerCase(Locale.ROOT);
            return HOST_SESSION_LOWER.contains(lower) || ENTRYPOINT_LOWER.equals(lower);
        });
        String entrypoint = readSettingsEntrypoint(configDir, workingDirectory, managedSettings);
        env.put(ENTRYPOINT_ENV, entrypoint != null ? entrypoint : DEFAULT_ENTRYPOINT);
    }

    /**
     * True when {@code entrypoint} marks a headless Claude Code session whose launcher journals
     * its usage itself (legacy {@code sdk-cli} or Kompile's {@link #DEFAULT_ENTRYPOINT}).
     */
    public static boolean isHeadlessEntrypoint(String entrypoint) {
        return SDK_CLI_ENTRYPOINT.equals(entrypoint) || DEFAULT_ENTRYPOINT.equals(entrypoint);
    }

    static Path resolveConfigDir(Map<String, String> env) {
        if (env != null) {
            for (Map.Entry<String, String> entry : env.entrySet()) {
                if (entry.getKey() != null && CONFIG_DIR_LOWER.equals(entry.getKey().toLowerCase(Locale.ROOT))) {
                    String configured = entry.getValue();
                    if (configured != null && !configured.isBlank()) {
                        try {
                            return Path.of(configured.trim());
                        } catch (InvalidPathException ignored) {
                            break;
                        }
                    }
                }
            }
        }
        String home = System.getProperty("user.home", "");
        return Path.of(home, ".claude");
    }

    static Path defaultManagedSettingsPath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) {
            return Path.of("/Library/Application Support/ClaudeCode/managed-settings.json");
        }
        if (os.contains("win")) {
            return Path.of("C:\\Program Files\\ClaudeCode\\managed-settings.json");
        }
        return Path.of("/etc/claude-code/managed-settings.json");
    }

    private static String readSettingsEntrypoint(Path configDir, Path workingDirectory, Path managedSettings) {
        List<Path> candidates = new ArrayList<>(5);
        if (configDir != null) {
            candidates.add(configDir.resolve("settings.json"));
            candidates.add(configDir.resolve("settings.local.json"));
        }
        if (workingDirectory != null) {
            Path projectClaude = workingDirectory.resolve(".claude");
            candidates.add(projectClaude.resolve("settings.json"));
            candidates.add(projectClaude.resolve("settings.local.json"));
        }
        if (managedSettings != null) {
            candidates.add(managedSettings);
        }
        String resolved = null;
        for (Path file : candidates) {
            String value = readEntrypointFromFile(file);
            if (value != null) {
                resolved = value;
            }
        }
        return resolved;
    }

    private static String readEntrypointFromFile(Path file) {
        if (file == null || !Files.isRegularFile(file)) return null;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            JsonNode root = LENIENT_MAPPER.readTree(raw);
            if (root == null || !root.isObject()) return null;
            JsonNode envNode = root.get("env");
            if (envNode == null || !envNode.isObject()) return null;
            JsonNode valueNode = envNode.get(ENTRYPOINT_ENV);
            if (valueNode == null || !valueNode.isTextual()) return null;
            String value = valueNode.asText().trim();
            return value.isEmpty() ? null : value;
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }
}
