/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import ai.kompile.cli.common.KompileHome;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The Kompile MCP server an agy ACP session started by a Kompile server process (kompile-app's
 * agent lane, the orchestrator) gets: the installed {@code kompile mcp-stdio}, given to the
 * session in {@code session/new}'s {@code mcpServers}.
 * <p>
 * Verified against agy 1.5.18: agy advertises no HTTP or SSE MCP transport over ACP, so a
 * remote server in {@code session/new} is never connected; a stdio one is, under its own name,
 * with every tool it lists declared eagerly ({@code mcp_kompile_<tool>}). agy reads no
 * {@code .agents/mcp_config.json} of the cwd or an added directory over ACP. When the user-wide
 * {@code ~/.gemini/config/mcp_config.json} also names a {@code kompile} server, agy keeps that
 * one; the CLI writes it without a working directory, so it runs in agy's working directory too.
 */
public final class AgyKompileServer {

    /** The server name; agy declares its tools as {@code mcp_kompile_<tool>}. */
    public static final String NAME = "kompile";

    private AgyKompileServer() {
    }

    /**
     * The Kompile server {@code launcher} runs for an agy session in {@code workingDirectory},
     * reaching the Kompile server at {@code kompileUrl} for its server-backed tools (null for
     * project-local ones); null when there is no launcher.
     */
    public static AgyAcpSession.McpServer forSession(String launcher, Path workingDirectory, String kompileUrl) {
        if (launcher == null || launcher.isBlank()) return null;
        List<String> args = new ArrayList<>(List.of("mcp-stdio", "--work-dir",
                (workingDirectory == null ? Path.of(".") : workingDirectory).toAbsolutePath().normalize().toString()));
        if (kompileUrl != null && !kompileUrl.isBlank()) {
            args.add("--url");
            args.add(kompileUrl.trim());
        }
        return AgyAcpSession.McpServer.stdio(NAME, launcher, args, Map.of());
    }

    /** The installed kompile launcher ({@link #launcher}); null when none is installed. */
    public static String installedLauncher() {
        return launcher(System.getProperties(), System.getenv(), KompileHome.installDirectory().toPath());
    }

    /**
     * The kompile launcher: {@code kompile.cli.binary} / {@code KOMPILE_CLI_BINARY} when set and
     * executable, else the installation's {@code bin/kompile}; null when neither is.
     */
    static String launcher(Properties properties, Map<String, String> environment, Path installDirectory) {
        for (String configured : new String[]{properties.getProperty("kompile.cli.binary"),
                environment.get("KOMPILE_CLI_BINARY")}) {
            if (configured != null && !configured.isBlank() && Files.isExecutable(Path.of(configured.trim()))) {
                return Path.of(configured.trim()).toAbsolutePath().normalize().toString();
            }
        }
        if (installDirectory == null) return null;
        Path installed = installDirectory.resolve("bin").resolve("kompile").toAbsolutePath().normalize();
        return Files.isRegularFile(installed) && Files.isExecutable(installed) ? installed.toString() : null;
    }
}
