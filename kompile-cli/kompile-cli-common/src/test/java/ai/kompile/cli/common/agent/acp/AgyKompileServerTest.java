/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Kompile server a server-side agy session gets: the installed {@code kompile mcp-stdio}. */
class AgyKompileServerTest {

    @TempDir
    Path tempDir;

    @Test
    void aSessionGetsTheInstalledStdioServerInItsWorkingDirectory() {
        Path work = tempDir.resolve("project");
        AgyAcpSession.McpServer server = AgyKompileServer.forSession("/opt/kompile/bin/kompile", work,
                "http://localhost:8080");

        assertEquals("kompile", server.name(), "agy declares its tools as mcp_kompile_<tool>");
        assertFalse(server.isRemote(), "agy takes no remote server over ACP");
        assertEquals("/opt/kompile/bin/kompile", server.command());
        assertEquals(List.of("mcp-stdio", "--work-dir", work.toAbsolutePath().normalize().toString(),
                "--url", "http://localhost:8080"), server.args());

        assertEquals(List.of("mcp-stdio", "--work-dir", work.toAbsolutePath().normalize().toString()),
                AgyKompileServer.forSession("/opt/kompile/bin/kompile", work, null).args(),
                "no Kompile URL keeps the tools project-local");
        assertNull(AgyKompileServer.forSession(null, work, null), "no launcher, no server");

        AgyAcpSession.McpServer withEnv = AgyKompileServer.forSession("/opt/kompile/bin/kompile", work, null,
                Map.of("KOMPILE_TOOL_SESSION_ID", "sess-123"));
        assertEquals(Map.of("KOMPILE_TOOL_SESSION_ID", "sess-123"), withEnv.env());
    }

    @Test
    void theLauncherIsTheConfiguredBinaryElseTheInstallationsBinKompile() throws Exception {
        Path install = tempDir.resolve("install");
        Path installed = Files.createDirectories(install.resolve("bin")).resolve("kompile");
        Files.writeString(installed, "#!/bin/sh\n");
        assertTrue(installed.toFile().setExecutable(true));
        Path configured = tempDir.resolve("configured-kompile");
        Files.writeString(configured, "#!/bin/sh\n");
        assertTrue(configured.toFile().setExecutable(true));

        assertEquals(installed.toString(), AgyKompileServer.launcher(new Properties(), Map.of(), install));
        Properties properties = new Properties();
        properties.setProperty("kompile.cli.binary", configured.toString());
        assertEquals(configured.toString(), AgyKompileServer.launcher(properties, Map.of(), install));
        assertEquals(configured.toString(), AgyKompileServer.launcher(new Properties(),
                Map.of("KOMPILE_CLI_BINARY", configured.toString()), install));
        assertEquals(installed.toString(), AgyKompileServer.launcher(new Properties(),
                Map.of("KOMPILE_CLI_BINARY", tempDir.resolve("missing").toString()), install),
                "a configured binary that is not there is passed over");
        assertNull(AgyKompileServer.launcher(new Properties(), Map.of(), tempDir.resolve("no-install")));
    }
}
