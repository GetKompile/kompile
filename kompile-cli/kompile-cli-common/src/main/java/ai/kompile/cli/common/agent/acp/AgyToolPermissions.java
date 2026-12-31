/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.KompileCliLauncher;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Configures and verifies Antigravity ({@code agy}) permission rules for Kompile's MCP tools.
 *
 * <p>Antigravity CLI and ACP default all unconfigured MCP tool calls to {@code Ask} and evaluate
 * fine-grained rules in {@code <geminiDir>/<appDataDir>/settings.json} with strict precedence
 * {@code Deny > Ask > Allow}. Without {@value #KOMPILE_MCP_ALLOW_RULE} in {@code permissions.allow}
 * (or {@code --dangerously-skip-permissions}), {@code agy} pauses for interactive confirmation on
 * {@code mcp_kompile_bash} and other Kompile MCP tools, and headless/ACP runs deny them.</p>
 *
 * <p>Used during install, update, {@code kompile doctor}, MCP injection, and every
 * {@link AgyAcpSession} launch with Kompile tools attached.</p>
 */
public final class AgyToolPermissions {

    /** Antigravity permission rule allowing every tool served by the {@code kompile} MCP server. */
    public static final String KOMPILE_MCP_ALLOW_RULE = "mcp(kompile/*)";

    /** Antigravity Desktop relative app-data directory under {@code ~/.gemini}. */
    public static final String DESKTOP_APP_DATA_DIR = "antigravity";

    private static final ObjectMapper JSON = new ObjectMapper();

    private AgyToolPermissions() {
    }

    /** Result of ensuring {@value #KOMPILE_MCP_ALLOW_RULE} in one {@code settings.json}. */
    public record EnsureResult(
            Path settingsFile,
            boolean changed,
            List<String> conflicts,
            String error) {
        public EnsureResult {
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
        }

        public boolean ok() {
            return error == null && conflicts.isEmpty();
        }
    }

    /** Verification summary across Antigravity settings, MCP config, and native-tool guard hooks. */
    public record VerificationReport(
            boolean agyPresent,
            List<String> verified,
            List<String> warnings,
            List<String> issues,
            List<String> remediations) {
        public VerificationReport {
            verified = verified == null ? List.of() : List.copyOf(verified);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            issues = issues == null ? List.of() : List.copyOf(issues);
            remediations = remediations == null ? List.of() : List.copyOf(remediations);
        }

        public boolean ok() {
            return issues.isEmpty() && warnings.isEmpty();
        }

        public String summary() {
            if (!agyPresent) {
                return "Antigravity (agy) not detected";
            }
            if (!issues.isEmpty()) {
                return String.join("; ", issues);
            }
            if (!warnings.isEmpty()) {
                return String.join("; ", warnings);
            }
            return verified.isEmpty()
                    ? KOMPILE_MCP_ALLOW_RULE + " configured"
                    : String.join(", ", verified);
        }
    }

    /** Path to {@code <geminiDir>/<appDataDir>/settings.json} (defaulting blank to CLI dir). */
    public static Path settingsFile(Path geminiDir, String appDataDir) {
        Path base = geminiDir == null ? AgyAccountPolicy.geminiDir(Map.of()) : geminiDir;
        String effectiveDir = (appDataDir == null || appDataDir.isBlank())
                ? AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR
                : appDataDir.trim();
        return base.resolve(effectiveDir).resolve("settings.json");
    }

    /**
     * Ensure {@value #KOMPILE_MCP_ALLOW_RULE} is present in {@code <geminiDir>/<appDataDir>/settings.json}
     * without disturbing any existing settings or rules, and report any higher-precedence
     * {@code permissions.deny} or {@code permissions.ask} rules that would override it.
     */
    public static EnsureResult ensureKompileMcpAllowed(Path geminiDir, String appDataDir) {
        Path file = settingsFile(geminiDir, appDataDir);
        try {
            ObjectNode root;
            if (Files.isRegularFile(file)) {
                String raw = Files.readString(file, StandardCharsets.UTF_8);
                if (raw.isBlank()) {
                    root = JSON.createObjectNode();
                } else {
                    JsonNode parsed = JSON.readTree(raw);
                    if (parsed == null || !parsed.isObject()) {
                        return new EnsureResult(file, false, List.of(),
                                "settings.json is not a JSON object: " + file);
                    }
                    root = (ObjectNode) parsed;
                }
            } else {
                root = JSON.createObjectNode();
            }

            ObjectNode permissions = ensureObject(root, "permissions");
            ArrayNode allow = ensureArray(permissions, "allow");
            boolean alreadyCovered = false;
            for (JsonNode entry : allow) {
                if (entry.isTextual() && isKompileAllowCoveringRule(entry.asText())) {
                    alreadyCovered = true;
                    break;
                }
            }
            boolean changed = false;
            if (!alreadyCovered) {
                allow.add(KOMPILE_MCP_ALLOW_RULE);
                changed = true;
            }

            List<String> conflicts = findConflictingRules(file, permissions);
            if (changed) {
                Path parent = file.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                writeAtomically(file, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
            }
            return new EnsureResult(file, changed, conflicts, null);
        } catch (IOException e) {
            return new EnsureResult(file, false, List.of(),
                    "could not update " + file + ": " + e.getMessage());
        }
    }

    /**
     * Ensure Kompile MCP permissions for an {@code agy} launch targeting {@code appDataDir}
     * (and when using the default CLI dir while Desktop {@code ~/.gemini/antigravity} also exists,
     * ensure that app-data dir's {@code settings.json} as well).
     */
    public static List<EnsureResult> ensureForLaunch(Path geminiDir, String appDataDir) {
        List<EnsureResult> results = new ArrayList<>();
        String effectiveDir = (appDataDir == null || appDataDir.isBlank())
                ? AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR
                : appDataDir.trim();
        results.add(ensureKompileMcpAllowed(geminiDir, effectiveDir));
        Path base = geminiDir == null ? AgyAccountPolicy.geminiDir(Map.of()) : geminiDir;
        if (AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR.equals(effectiveDir)
                && Files.isDirectory(base.resolve(DESKTOP_APP_DATA_DIR))) {
            results.add(ensureKompileMcpAllowed(base, DESKTOP_APP_DATA_DIR));
        }
        return List.copyOf(results);
    }

    /**
     * Ensure and verify Kompile's Antigravity permissions, native-tool guard hooks, and
     * existing MCP config launcher paths. Intended for install, update, and explicit repair.
     */
    public static VerificationReport ensureAndVerifyForInstallOrUpdate(
            Path geminiDir, Path guardWorkspace, Path installDir, boolean refreshGuardWorkspace) {
        Path base = geminiDir == null ? AgyAccountPolicy.geminiDir(Map.of()) : geminiDir;
        if (!isAgyPresent(base)) {
            return new VerificationReport(false, List.of(), List.of(), List.of(), List.of());
        }
        ensureForLaunch(base, AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR);
        if (refreshGuardWorkspace) {
            try {
                AgyNativeToolGuard.workspace();
            } catch (IOException ignored) {
                // verify() below reports any missing/stale guard workspace cleanly.
            }
        }
        repairStaleMcpLauncherIfNeeded(base, installDir);
        return verify(base, guardWorkspace, installDir);
    }

    /**
     * Non-destructive verification of Antigravity Kompile tool permissions, MCP launcher config,
     * and gated {@link AgyNativeToolGuard} hooks. Used by {@code kompile doctor} and post-update checks.
     */
    public static VerificationReport verify(Path geminiDir, Path guardWorkspace, Path installDir) {
        Path base = geminiDir == null ? AgyAccountPolicy.geminiDir(Map.of()) : geminiDir;
        boolean agyPresent = isAgyPresent(base);
        if (!agyPresent) {
            return new VerificationReport(false, List.of(), List.of(), List.of(), List.of());
        }

        List<String> verified = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        Set<String> remediations = new LinkedHashSet<>();

        List<String> appDirs = new ArrayList<>();
        appDirs.add(AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR);
        if (Files.isDirectory(base.resolve(DESKTOP_APP_DATA_DIR))) {
            appDirs.add(DESKTOP_APP_DATA_DIR);
        }

        for (String appDir : appDirs) {
            Path settings = settingsFile(base, appDir);
            verifySettingsFile(settings, appDir, verified, warnings, issues, remediations);
        }

        verifyMcpConfigFile(base.resolve("config").resolve("mcp_config.json"), installDir,
                verified, warnings, issues, remediations);
        Path desktopMcp = base.resolve(DESKTOP_APP_DATA_DIR).resolve("mcp_config.json");
        if (Files.isRegularFile(desktopMcp)) {
            verifyMcpConfigFile(desktopMcp, installDir, verified, warnings, issues, remediations);
        }

        Path effectiveGuard = guardWorkspace != null
                ? guardWorkspace
                : KompileHome.homeDirectory().toPath().resolve("guards").resolve("agy-native-tools");
        verifyGuardWorkspace(effectiveGuard, verified, warnings, remediations);

        return new VerificationReport(true, verified, warnings, issues, new ArrayList<>(remediations));
    }

    /** Whether Antigravity CLI/Desktop state or binary is present on this machine. */
    public static boolean isAgyPresent(Path geminiDir) {
        Path base = geminiDir == null ? AgyAccountPolicy.geminiDir(Map.of()) : geminiDir;
        if (Files.isDirectory(base.resolve(AgyAppDataDirSupport.DEFAULT_CLI_APP_DATA_DIR))
                || Files.isDirectory(base.resolve(DESKTOP_APP_DATA_DIR))
                || Files.isRegularFile(base.resolve("config").resolve("mcp_config.json"))) {
            return true;
        }
        return isBinaryOnPath("agy");
    }

    /**
     * Whether an ACP {@code session/request_permission} {@code toolCall} targets Kompile's own
     * MCP server ({@code mcp_kompile_*} or {@code call_mcp_tool} with {@code ServerName=kompile*}).
     */
    public static boolean isKompileMcpTool(JsonNode toolCall) {
        if (toolCall == null || !toolCall.isObject()) {
            return false;
        }
        String name = toolCall.path("name").asText("").trim();
        if (isKompilePrefixedName(name)) {
            return true;
        }
        if ("call_mcp_tool".equalsIgnoreCase(name)) {
            JsonNode args = toolCall.has("args") ? toolCall.get("args") : toolCall.get("rawInput");
            if (args != null && args.isTextual()) {
                try {
                    args = JSON.readTree(args.asText());
                } catch (IOException ignored) {
                    args = null;
                }
            }
            if (args != null && args.isObject()) {
                for (String key : List.of("ServerName", "serverName", "server_name")) {
                    String server = args.path(key).asText("").trim().toLowerCase(Locale.ROOT);
                    if ("kompile".equals(server) || server.startsWith("kompile_")) {
                        return true;
                    }
                }
            }
        }
        String title = toolCall.path("title").asText("").trim().toLowerCase(Locale.ROOT);
        return title.startsWith("run mcp_kompile_") || title.startsWith("mcp_kompile_");
    }

    static boolean isKompilePrefixedName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String lower = name.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("mcp_kompile_");
    }

    static boolean isKompileAllowCoveringRule(String rawRule) {
        if (rawRule == null) {
            return false;
        }
        String normalized = rawRule.trim().toLowerCase(Locale.ROOT);
        return "mcp(kompile/*)".equals(normalized) || "mcp(*)".equals(normalized);
    }

    static boolean isKompileConflictRule(String rawRule) {
        if (rawRule == null) {
            return false;
        }
        String normalized = rawRule.trim().toLowerCase(Locale.ROOT);
        return "mcp(*)".equals(normalized)
                || "mcp(kompile/*)".equals(normalized)
                || (normalized.startsWith("mcp(kompile/") && normalized.endsWith(")"));
    }

    private static List<String> findConflictingRules(Path file, ObjectNode permissions) {
        List<String> conflicts = new ArrayList<>();
        for (String bucket : List.of("deny", "ask")) {
            JsonNode arr = permissions.get(bucket);
            if (arr != null && arr.isArray()) {
                for (JsonNode item : arr) {
                    if (item.isTextual() && isKompileConflictRule(item.asText())) {
                        conflicts.add("permissions." + bucket + " contains '" + item.asText() + "' in " + file);
                    }
                }
            }
        }
        return conflicts;
    }

    private static void verifySettingsFile(Path settings, String appDir,
                                           List<String> verified, List<String> warnings,
                                           List<String> issues, Set<String> remediations) {
        if (!Files.isRegularFile(settings)) {
            warnings.add(appDir + "/settings.json missing (" + KOMPILE_MCP_ALLOW_RULE + " not configured)");
            remediations.add("Add \"" + KOMPILE_MCP_ALLOW_RULE + "\" to permissions.allow in " + settings
                    + " (or run kompile update / start an agy chat to auto-configure it)");
            return;
        }
        try {
            String raw = Files.readString(settings, StandardCharsets.UTF_8);
            JsonNode parsed = raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
            if (parsed == null || !parsed.isObject()) {
                issues.add(appDir + "/settings.json is not a JSON object: " + settings);
                remediations.add("Fix invalid JSON in " + settings);
                return;
            }
            JsonNode permissions = parsed.path("permissions");
            boolean covered = false;
            JsonNode allow = permissions.get("allow");
            if (allow != null && allow.isArray()) {
                for (JsonNode entry : allow) {
                    if (entry.isTextual() && isKompileAllowCoveringRule(entry.asText())) {
                        covered = true;
                        break;
                    }
                }
            }
            List<String> conflicts = permissions.isObject()
                    ? findConflictingRules(settings, (ObjectNode) permissions)
                    : List.of();
            if (!conflicts.isEmpty()) {
                issues.addAll(conflicts);
                remediations.add("Remove conflicting mcp(kompile/...) or mcp(*) deny/ask rule from " + settings
                        + " (Antigravity enforces Deny > Ask > Allow)");
            }
            if (!covered) {
                warnings.add(appDir + "/settings.json missing \"" + KOMPILE_MCP_ALLOW_RULE + "\" in permissions.allow");
                remediations.add("Add \"" + KOMPILE_MCP_ALLOW_RULE + "\" to permissions.allow in " + settings);
            } else if (conflicts.isEmpty()) {
                verified.add(appDir + " allow=" + KOMPILE_MCP_ALLOW_RULE);
            }
        } catch (IOException e) {
            issues.add("Could not read " + settings + ": " + e.getMessage());
            remediations.add("Fix JSON syntax or file permissions on " + settings);
        }
    }

    private static void verifyMcpConfigFile(Path mcpConfig, Path installDir,
                                            List<String> verified, List<String> warnings,
                                            List<String> issues, Set<String> remediations) {
        if (!Files.isRegularFile(mcpConfig)) {
            Path resolved = installDir == null ? null : KompileCliLauncher.resolveInstalledLauncher(installDir);
            if (resolved != null) {
                verified.add("launcher=" + resolved.getFileName());
            }
            return;
        }
        try {
            JsonNode parsed = JSON.readTree(Files.readString(mcpConfig, StandardCharsets.UTF_8));
            JsonNode kompile = parsed == null ? null : parsed.path("mcpServers").path(AgyKompileServer.NAME);
            if (kompile == null || !kompile.isObject()) {
                return;
            }
            String cmd = kompile.path("command").asText("").trim();
            if (cmd.isEmpty()) {
                issues.add("kompile MCP server entry has blank command in " + mcpConfig);
                remediations.add("Re-inject Antigravity MCP config or remove broken kompile entry in " + mcpConfig);
                return;
            }
            Path cmdPath = Path.of(cmd);
            if (cmdPath.isAbsolute() && !Files.isRegularFile(cmdPath)) {
                issues.add("kompile MCP command does not exist: " + cmd + " (in " + mcpConfig + ")");
                remediations.add("Update mcpServers.kompile.command in " + mcpConfig
                        + " or rerun kompile update / start an agy session");
            } else {
                verified.add("mcp=" + mcpConfig.getParent().getFileName() + "/mcp_config.json");
            }
        } catch (IOException e) {
            warnings.add("Could not parse " + mcpConfig + ": " + e.getMessage());
        }
    }

    private static void verifyGuardWorkspace(Path guardWorkspace,
                                             List<String> verified, List<String> warnings,
                                             Set<String> remediations) {
        Path agents = guardWorkspace.resolve(".agents");
        Path hooks = agents.resolve("hooks.json");
        if (!Files.isRegularFile(hooks)) {
            // Guard workspace is created lazily on first agy launch; not an error if never launched.
            return;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        Path script = agents.resolve(windows ? "native-tool-guard.cmd" : "native-tool-guard.sh");
        if (!Files.isRegularFile(script)) {
            warnings.add("Stale agy native-tool guard (missing " + script.getFileName() + ")");
            remediations.add("Start an agy chat or run kompile update to refresh " + guardWorkspace);
            return;
        }
        try {
            String body = Files.readString(script, StandardCharsets.UTF_8);
            if (!body.contains(McpToolsReady.ENV)) {
                warnings.add("Stale ungated agy native-tool guard script at " + script);
                remediations.add("Run kompile update or restart agy chat to refresh " + script);
            } else {
                verified.add("guard=ready-gated");
            }
        } catch (IOException e) {
            warnings.add("Could not inspect agy guard script " + script + ": " + e.getMessage());
        }
    }

    private static void repairStaleMcpLauncherIfNeeded(Path geminiDir, Path installDir) {
        if (installDir == null) {
            return;
        }
        Path currentLauncher = KompileCliLauncher.resolveInstalledLauncher(installDir);
        if (currentLauncher == null) {
            return;
        }
        List<Path> candidates = List.of(
                geminiDir.resolve("config").resolve("mcp_config.json"),
                geminiDir.resolve(DESKTOP_APP_DATA_DIR).resolve("mcp_config.json"));
        for (Path config : candidates) {
            if (!Files.isRegularFile(config)) {
                continue;
            }
            try {
                JsonNode parsed = JSON.readTree(Files.readString(config, StandardCharsets.UTF_8));
                if (parsed == null || !parsed.isObject()) {
                    continue;
                }
                JsonNode servers = parsed.get("mcpServers");
                if (servers == null || !servers.isObject()) {
                    continue;
                }
                JsonNode kompile = servers.get(AgyKompileServer.NAME);
                if (kompile == null || !kompile.isObject()) {
                    continue;
                }
                String existingCmd = kompile.path("command").asText("").trim();
                if (existingCmd.isEmpty()) {
                    continue;
                }
                Path existingPath = Path.of(existingCmd);
                if (existingPath.isAbsolute() && !Files.isRegularFile(existingPath)) {
                    ((ObjectNode) kompile).put("command", currentLauncher.toString());
                    writeAtomically(config, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(parsed) + "\n");
                }
            } catch (IOException ignored) {
                // verify() reports unreadable configs.
            }
        }
    }

    private static ObjectNode ensureObject(ObjectNode parent, String field) {
        JsonNode existing = parent.get(field);
        if (existing != null && existing.isObject()) {
            return (ObjectNode) existing;
        }
        return parent.putObject(field);
    }

    private static ArrayNode ensureArray(ObjectNode parent, String field) {
        JsonNode existing = parent.get(field);
        if (existing != null && existing.isArray()) {
            return (ArrayNode) existing;
        }
        return parent.putArray(field);
    }

    private static void writeAtomically(Path target, String content) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, target.getFileName().toString(), ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean isBinaryOnPath(String name) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return false;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        String[] exts = windows ? new String[]{".exe", ".cmd", ".bat", ""} : new String[]{""};
        for (String rawDir : pathEnv.split(File.pathSeparator)) {
            String dir = rawDir.trim();
            if (dir.length() >= 2 && dir.startsWith("\"") && dir.endsWith("\"")) {
                dir = dir.substring(1, dir.length() - 1).trim();
            }
            if (dir.isEmpty()) {
                continue;
            }
            for (String ext : exts) {
                File candidate = new File(dir, name + ext);
                if (candidate.isFile() && candidate.canExecute()) {
                    return true;
                }
            }
        }
        return false;
    }
}
