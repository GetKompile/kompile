/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.orchestrator.integration.cli;

import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An orchestrated agy turn works on Kompile's tools, with agy's own file, shell and web tools redirected. */
class CliAgentExecutorAgyToolsTest {

    @TempDir
    Path tempDir;
    private String realHome;

    @BeforeEach
    void temporaryHome() {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
    }

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", realHome);
    }

    @Test
    void theTurnGetsTheProjectLocalKompileServerAndTheNativeToolGuard() throws Exception {
        Path work = Files.createDirectories(tempDir.resolve("project"));

        CliAgentExecutor.AcpSetup setup = CliAgentExecutor.acpSetup("/opt/kompile/bin/kompile", work, true, "agy-cli");

        assertEquals(1, setup.mcpServers().size());
        AgyAcpSession.McpServer kompile = setup.mcpServers().get(0);
        assertEquals("kompile", kompile.name());
        assertEquals("/opt/kompile/bin/kompile", kompile.command());
        assertEquals(List.of("mcp-stdio", "--work-dir", work.toAbsolutePath().normalize().toString()), kompile.args());
        List<String> arguments = setup.arguments();
        assertEquals(List.of("acp", "--dangerously-skip-permissions"), arguments.subList(0, 2));
        int addDir = arguments.indexOf("--add-dir");
        assertTrue(addDir > 0, arguments.toString());
        Path guard = Path.of(arguments.get(addDir + 1));
        assertTrue(guard.startsWith(tempDir.resolve("home").resolve(".kompile")), guard.toString());
        assertTrue(Files.isRegularFile(guard.resolve(".agents").resolve("hooks.json")), guard.toString());
    }

    @Test
    void withoutAKompileLauncherAgyKeepsItsOwnTools() throws Exception {
        CliAgentExecutor.AcpSetup setup = CliAgentExecutor.acpSetup(null, tempDir, false, "agy-cli");

        assertEquals(List.of(), setup.mcpServers());
        assertEquals(AgyAcpSession.serverArguments(false), setup.arguments(),
                "no guard would leave agy toolless");
    }
}
