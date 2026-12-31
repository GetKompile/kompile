/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves and retries Antigravity ({@code agy acp}) cross-app {@code --app-data-dir} mismatches
 * when resuming a conversation created by another Antigravity app (for example Antigravity Desktop
 * under {@code ~/.gemini/antigravity} vs Antigravity CLI under {@code ~/.gemini/antigravity-cli}).
 */
public final class AgyAppDataDirSupport {

    public static final String APP_DATA_DIR_FLAG = "--app-data-dir";
    public static final String DEFAULT_CLI_APP_DATA_DIR = "antigravity-cli";

    /** Matches agy's cross-app session error: {@code belongs to another app (app data dir "antigravity")}. */
    private static final Pattern OTHER_APP_DATA_DIR_PATTERN =
            Pattern.compile("belongs to another app \\(app data dir \"([^\"]+)\"\\)");

    private AgyAppDataDirSupport() { }

    /**
     * Extract a safe relative {@code --app-data-dir} name from an agy cross-app resume error
     * such as {@code belongs to another app (app data dir "antigravity")}. Returns null if absent
     * or unsafe (agy requires a relative directory name, never an absolute path or traversal).
     */
    public static String extractRequiredAppDataDir(String errorMessage) {
        if (errorMessage == null || errorMessage.isBlank()) {
            return null;
        }
        Matcher matcher = OTHER_APP_DATA_DIR_PATTERN.matcher(errorMessage);
        if (!matcher.find()) {
            return null;
        }
        String dir = matcher.group(1).trim();
        return isSafeRelativeAppDataDir(dir) ? dir : null;
    }

    public static boolean isSafeRelativeAppDataDir(String dir) {
        return dir != null && !dir.isBlank() && !dir.equals(".") && !dir.equals("..")
                && dir.matches("[A-Za-z0-9._-]+");
    }

    /** Current {@code --app-data-dir} value in {@code arguments}, or null when unspecified. */
    public static String currentAppDataDir(List<String> arguments) {
        if (arguments == null) {
            return null;
        }
        for (int i = 0; i < arguments.size(); i++) {
            String arg = arguments.get(i);
            if ((APP_DATA_DIR_FLAG.equals(arg) || "--app_data_dir".equals(arg)) && i + 1 < arguments.size()) {
                return arguments.get(i + 1);
            }
            if (arg.startsWith(APP_DATA_DIR_FLAG + "=")) {
                return arg.substring((APP_DATA_DIR_FLAG + "=").length());
            }
            if (arg.startsWith("--app_data_dir=")) {
                return arg.substring("--app_data_dir=".length());
            }
        }
        return null;
    }

    /** Return a copy of {@code launch} targeting {@code appDataDir} via {@code --app-data-dir}. */
    public static AgyAcpSession.Launch withAppDataDir(AgyAcpSession.Launch launch, String appDataDir) {
        Objects.requireNonNull(launch, "launch");
        if (!isSafeRelativeAppDataDir(appDataDir)) {
            throw new IllegalArgumentException("Invalid relative --app-data-dir: " + appDataDir);
        }
        List<String> existing = launch.arguments();
        List<String> updated = new ArrayList<>(existing.size() + 2);
        for (int i = 0; i < existing.size(); i++) {
            String arg = existing.get(i);
            if (APP_DATA_DIR_FLAG.equals(arg) || "--app_data_dir".equals(arg)) {
                i++;
                continue;
            }
            if (arg.startsWith(APP_DATA_DIR_FLAG + "=") || arg.startsWith("--app_data_dir=")) {
                continue;
            }
            updated.add(arg);
        }
        updated.add(APP_DATA_DIR_FLAG);
        updated.add(appDataDir);
        String newIdentity = (launch.identity() == null ? "" : launch.identity()) + "|app-data-dir=" + appDataDir;
        return new AgyAcpSession.Launch(
                launch.binary(),
                updated,
                launch.workingDirectory(),
                launch.environment(),
                newIdentity,
                launch.skipPermissions(),
                launch.mcpServers(),
                launch.systemPromptAppend(),
                launch.awaitKompileTools());
    }

    /**
     * Open (or resume) an {@link AgyAcpSession}, automatically retrying once with
     * {@code --app-data-dir <dir>} when {@code agy} reports that {@code resumeSessionId} belongs
     * to another Antigravity app (such as Antigravity Desktop's {@code "antigravity"}).
     */
    public static String openWithAppDataDirRetry(AgyAcpSession session, AgyAcpSession.Launch launch,
                                                 String resumeSessionId) throws AgyAcpSession.NotStartedException {
        return openWithAppDataDirRetry(session, launch, resumeSessionId, null);
    }

    /**
     * {@link #openWithAppDataDirRetry(AgyAcpSession, AgyAcpSession.Launch, String)} with an
     * optional {@code retryLaunch} builder invoked when a cross-app retry resolves
     * {@code requiredDir}. Callers use this to inject {@code <geminiDir>/<requiredDir>/mcp_config.json}
     * and record {@code requiredDir} so subsequent turns keep the same launch identity and reuse
     * the live {@code agy acp} process without restarting it.
     */
    public static String openWithAppDataDirRetry(AgyAcpSession session, AgyAcpSession.Launch launch,
                                                 String resumeSessionId,
                                                 Function<String, AgyAcpSession.Launch> retryLaunch)
            throws AgyAcpSession.NotStartedException {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(launch, "launch");
        try {
            return session.open(launch, resumeSessionId);
        } catch (AgyAcpSession.NotStartedException failure) {
            if (resumeSessionId == null || resumeSessionId.isBlank()) {
                throw failure;
            }
            String requiredDir = extractRequiredAppDataDir(failure.getMessage());
            if (requiredDir == null || requiredDir.equals(currentAppDataDir(launch.arguments()))) {
                throw failure;
            }
            AgyAcpSession.Launch retry = retryLaunch != null
                    ? retryLaunch.apply(requiredDir)
                    : withAppDataDir(launch, requiredDir);
            if (retry == null) {
                retry = withAppDataDir(launch, requiredDir);
            }
            return session.open(retry, resumeSessionId);
        }
    }
}
