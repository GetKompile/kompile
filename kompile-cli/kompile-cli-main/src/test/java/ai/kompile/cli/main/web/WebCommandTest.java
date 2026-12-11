/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.web;

import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.web.WebCommand.WebAppTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebCommandTest {

    @Test
    void helpListsAllSupportedWebApplicationsAndDefaultPorts() {
        CommandLine cmd = new CommandLine(new WebCommand());
        StringWriter out = new StringWriter();
        cmd.setOut(new PrintWriter(out));

        int exit = cmd.execute("--help");
        String help = out.toString();

        assertEquals(0, exit);
        for (String expected : new String[]{
                "auto",
                "chat-harness", "8081",
                "crawl-manager", "8082",
                "contextual-intelligence", "8083",
                "coding-tools", "8084",
                "model-staging", "8090",
                "admin", "8080",
                "kompile web --app chat-harness",
                "kompile web --app crawl-manager",
                "kompile web --app contextual-intelligence",
                "kompile web --app coding-tools",
                "kompile web --app model-staging",
                "kompile web --app admin"
        }) {
            assertTrue(help.contains(expected), "Expected `kompile web --help` to contain: " + expected + "\nActual:\n" + help);
        }
    }

    @Test
    void stopAndStatusHelpDocumentAppOption() {
        for (String sub : new String[]{"stop", "status"}) {
            CommandLine cmd = new CommandLine(new WebCommand());
            StringWriter out = new StringWriter();
            cmd.setOut(new PrintWriter(out));

            int exit = cmd.execute(sub, "--help");
            String help = out.toString();

            assertEquals(0, exit);
            assertTrue(help.contains("--app"), sub + " --help must document --app");
            assertTrue(help.contains("model-staging"), sub + " --help must mention model-staging");
            assertTrue(help.contains("coding-tools"), sub + " --help must mention coding-tools");
            assertTrue(help.contains("contextual-intelligence"), sub + " --help must mention contextual-intelligence");
        }
    }

    @Test
    void resolvesCanonicalAppNamesAndAliases() {
        assertEquals(Optional.of(WebAppTarget.CHAT_HARNESS), WebAppTarget.resolve("chat-harness"));
        assertEquals(Optional.of(WebAppTarget.CHAT_HARNESS), WebAppTarget.resolve("chat"));
        assertEquals(Optional.of(WebAppTarget.CRAWL_MANAGER), WebAppTarget.resolve("crawl-manager"));
        assertEquals(Optional.of(WebAppTarget.CRAWL_MANAGER), WebAppTarget.resolve("crawl"));
        assertEquals(Optional.of(WebAppTarget.CONTEXTUAL_INTELLIGENCE), WebAppTarget.resolve("contextual-intelligence"));
        assertEquals(Optional.of(WebAppTarget.CONTEXTUAL_INTELLIGENCE), WebAppTarget.resolve("ci"));
        assertEquals(Optional.of(WebAppTarget.CODING_TOOLS), WebAppTarget.resolve("coding-tools"));
        assertEquals(Optional.of(WebAppTarget.CODING_TOOLS), WebAppTarget.resolve("code"));
        assertEquals(Optional.of(WebAppTarget.MODEL_STAGING), WebAppTarget.resolve("model-staging"));
        assertEquals(Optional.of(WebAppTarget.MODEL_STAGING), WebAppTarget.resolve("staging"));
        assertEquals(Optional.of(WebAppTarget.ADMIN), WebAppTarget.resolve("admin"));
        assertEquals(Optional.of(WebAppTarget.ADMIN), WebAppTarget.resolve("server"));
        assertEquals(Optional.empty(), WebAppTarget.resolve("nonexistent-app"));
        assertTrue(WebCommand.isAutoPersona("auto"));
        assertTrue(WebCommand.isAutoPersona(null));
    }

    @Test
    void resolvesDefaultAndExplicitPortsIncludingExplicit8080() {
        assertEquals(8081, WebCommand.resolveEffectivePort(null, WebAppTarget.CHAT_HARNESS));
        assertEquals(8082, WebCommand.resolveEffectivePort(null, WebAppTarget.CRAWL_MANAGER));
        assertEquals(8083, WebCommand.resolveEffectivePort(null, WebAppTarget.CONTEXTUAL_INTELLIGENCE));
        assertEquals(8084, WebCommand.resolveEffectivePort(null, WebAppTarget.CODING_TOOLS));
        assertEquals(8090, WebCommand.resolveEffectivePort(null, WebAppTarget.MODEL_STAGING));
        assertEquals(8080, WebCommand.resolveEffectivePort(null, WebAppTarget.ADMIN));
        assertEquals(8080, WebCommand.resolveEffectivePort(null, null));

        // Explicit --port 8080 must NOT be overwritten by the companion app's default port
        assertEquals(8080, WebCommand.resolveEffectivePort(8080, WebAppTarget.CONTEXTUAL_INTELLIGENCE));
        assertEquals(8080, WebCommand.resolveEffectivePort(8080, WebAppTarget.CODING_TOOLS));
        assertEquals(9095, WebCommand.resolveEffectivePort(9095, WebAppTarget.MODEL_STAGING));
    }

    @Test
    void recognizesAllWebApplicationInstanceTypes() {
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_MAIN));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CHAT_HARNESS));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CHAT));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CRAWL_MANAGER));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CONTEXTUAL_INTELLIGENCE));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CODING_TOOLS));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_MODEL_STAGING));
        assertFalse(WebCommand.isWebInstanceType("kompile-cli"));
        assertFalse(WebCommand.isWebInstanceType(null));
    }

    @Test
    void serverJarWithLibrariesPastTwoGigabytesIsReportedAsUnstartable(@TempDir Path temp) throws Exception {
        assertNull(WebCommand.bootLauncherProblem(Integer.MAX_VALUE, true));
        assertNull(WebCommand.bootLauncherProblem(4_893_409_907L, false));
        String problem = WebCommand.bootLauncherProblem(4_893_409_907L, true);
        assertTrue(problem.contains("4.9 GB"), problem);
        assertTrue(problem.contains("past 2 GB"), problem);

        Path bootJar = temp.resolve("server.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(bootJar))) {
            zip.putNextEntry(new ZipEntry("BOOT-INF/lib/"));
            zip.closeEntry();
        }
        Path shadedJar = temp.resolve("cli.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(shadedJar))) {
            zip.putNextEntry(new ZipEntry("ai/kompile/Main.class"));
            zip.closeEntry();
        }
        Path nativeBinary = Files.writeString(temp.resolve("kompile-server"), "not a zip");
        assertTrue(WebCommand.hasNestedLibraries(bootJar.toFile()));
        assertFalse(WebCommand.hasNestedLibraries(shadedJar.toFile()));
        assertFalse(WebCommand.hasNestedLibraries(nativeBinary.toFile()));
    }

    @Test
    void unknownAppOptionFailsCleanly() {
        CommandLine cmd = new CommandLine(new WebCommand());
        int exit = cmd.execute("--app", "unknown-app-xyz");
        assertEquals(1, exit);
    }
}
