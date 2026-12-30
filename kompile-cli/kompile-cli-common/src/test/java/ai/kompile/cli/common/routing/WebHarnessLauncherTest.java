/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.routing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebHarnessLauncherTest {

    @TempDir
    Path tempDir;

    @Test
    void detectsInstalledChatHarnessAndCliBinary() throws Exception {
        Path binDir = tempDir.resolve("bin");
        Path libDir = tempDir.resolve("lib");
        Files.createDirectories(binDir);
        Files.createDirectories(libDir);
        Path cli = binDir.resolve("kompile");
        Files.writeString(cli, "#!/bin/sh\n");
        cli.toFile().setExecutable(true);

        assertFalse(WebHarnessLauncher.isInstalled(tempDir, cli));

        Files.writeString(libDir.resolve("kompile-chat-harness.jar"), "jar");
        assertTrue(WebHarnessLauncher.isInstalled(tempDir, cli));
        assertFalse(WebHarnessLauncher.isInstalled(tempDir, null));
    }

    @Test
    void extractsLocalUrlFromLaunchLogAndNormalizes() throws Exception {
        Path log = tempDir.resolve("web-harness-launch.log");
        Files.writeString(log, "Starting web harness...\nListening at http://127.0.0.1:37151\n");
        assertEquals("http://127.0.0.1:37151", WebHarnessLauncher.extractUrlFromLog(log));

        WebHarnessLauncher.LaunchResult running = WebHarnessLauncher.LaunchResult.running("http://localhost:37151/", true);
        assertTrue(running.ok());
        assertTrue(running.started());
        assertEquals("http://localhost:37151", running.chatUrl());
        assertEquals("http://localhost:37151/#/settings", running.chatSettingsUrl());
        assertEquals("http://localhost:37151/#/sources", running.chatSourcesUrl());
        assertNull(running.error());
    }

    @Test
    void buildsCompanionLaunchCommandsForWrapperAndJarFallback() throws Exception {
        assertNull(WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE));
        assertNull(WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.CODING_TOOLS_MODULE));

        Path libDir = tempDir.resolve("lib");
        Files.createDirectories(libDir);
        Files.writeString(libDir.resolve(CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_JAR), "jar");
        Files.writeString(libDir.resolve(CompanionModuleDetector.CODING_TOOLS_JAR), "jar");

        var ciJarCmd = WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE);
        assertTrue(ciJarCmd != null && ciJarCmd.contains("-jar"));
        assertTrue(ciJarCmd.stream().anyMatch(arg -> arg.startsWith("--spring.datasource.url=jdbc:h2:file:")
                && arg.contains("contextual-intelligence-db")));

        var ctJarCmd = WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.CODING_TOOLS_MODULE);
        assertTrue(ctJarCmd != null && ctJarCmd.contains("-jar"));
        assertFalse(ctJarCmd.stream().anyMatch(arg -> arg.startsWith("--spring.datasource.url=")));

        Path binDir = tempDir.resolve("bin");
        Files.createDirectories(binDir);
        Path ciWrapper = binDir.resolve("kompile-contextual-intelligence");
        Files.writeString(ciWrapper, "#!/bin/sh\n");
        ciWrapper.toFile().setExecutable(true);

        var ciWrapperCmd = WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE, false);
        assertEquals(ciWrapper.toAbsolutePath().normalize().toString(), ciWrapperCmd.get(0));
        assertEquals(2, ciWrapperCmd.size());

        // On Windows, ignore extensionless POSIX bash scripts and launch lib/<name>.jar via java.exe
        // (or cmd.exe /c bin/<name>.cmd when only .cmd exists).
        Path kourierWrapper = binDir.resolve("kompile-kourier");
        Files.writeString(kourierWrapper, "#!/usr/bin/env bash\n");
        kourierWrapper.toFile().setExecutable(true);
        Path kourierCmd = binDir.resolve("kompile-kourier.cmd");
        Files.writeString(kourierCmd, "@echo off\r\n");
        Path kourierJar = libDir.resolve(CompanionModuleDetector.KOURIER_JAR);
        Files.writeString(kourierJar, "jar");

        var winKourierJarCmd = WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.KOURIER_MODULE, true);
        assertTrue(winKourierJarCmd != null && winKourierJarCmd.contains("-jar"), "Windows should launch Kourier JAR: " + winKourierJarCmd);
        assertTrue(winKourierJarCmd.contains(kourierJar.toAbsolutePath().normalize().toString()), String.valueOf(winKourierJarCmd));
        assertFalse(winKourierJarCmd.get(0).endsWith("kompile-kourier"), String.valueOf(winKourierJarCmd));

        Files.delete(kourierJar);
        var winKourierCmdFallback = WebHarnessLauncher.buildCompanionCommand(tempDir, CompanionModuleDetector.KOURIER_MODULE, true);
        assertEquals("cmd.exe", winKourierCmdFallback.get(0));
        assertEquals("/c", winKourierCmdFallback.get(1));
        assertEquals(kourierCmd.toAbsolutePath().normalize().toString(), winKourierCmdFallback.get(2));
    }

    @Test
    void rejectsUnknownCompanionModuleAndNormalizesAliases() {
        assertEquals(CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE,
                WebHarnessLauncher.normalizeCompanionModule("contextual-intelligence"));
        assertEquals(CompanionModuleDetector.CODING_TOOLS_MODULE,
                WebHarnessLauncher.normalizeCompanionModule("coding-tools"));
        assertNull(WebHarnessLauncher.normalizeCompanionModule("nonexistent"));

        var result = WebHarnessLauncher.launchCompanionIfNeeded("nonexistent", null);
        assertFalse(result.ok());
        assertTrue(result.error().contains("Unsupported companion module"));
    }
}
