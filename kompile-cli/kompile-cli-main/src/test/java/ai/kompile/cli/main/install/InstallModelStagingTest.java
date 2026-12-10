/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.install;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstallModelStagingTest {

    @TempDir
    Path tempDir;

    @Test
    void localJarStagesIntoInstallDirAndStatusSucceeds() throws Exception {
        Path fakeJar = tempDir.resolve("kompile-model-staging-0.1.0-SNAPSHOT-exec.jar");
        Files.writeString(fakeJar, "stub-exec-jar");
        Path targetDir = tempDir.resolve("install-root");

        int installExit = new CommandLine(new InstallModelStaging()).execute(
                "--local", fakeJar.toString(),
                "--dir", targetDir.toString());
        assertEquals(0, installExit);
        Path staged = targetDir.resolve("lib").resolve(InstallModelStaging.JAR_NAME);
        assertTrue(Files.isRegularFile(staged));
        assertEquals("stub-exec-jar", Files.readString(staged));

        int statusExit = new CommandLine(new InstallModelStaging()).execute(
                "--status",
                "--dir", targetDir.toString());
        assertEquals(0, statusExit);
    }

    @Test
    void installMainRegistersModelStagingAliases() {
        CommandLine root = new CommandLine(new InstallMain());
        assertTrue(root.getSubcommands().containsKey("kompile-model-staging"));
        assertTrue(root.getSubcommands().containsKey("model-staging"));
        assertTrue(root.getSubcommands().containsKey("crawl-manager"));
        assertTrue(root.getSubcommands().containsKey("pipeline-serving"));
        assertTrue(root.getSubcommands().containsKey("coding-tools"));
        assertTrue(root.getSubcommands().containsKey("contextual-intelligence"));
        assertTrue(root.getSubcommands().containsKey("local-runtime"));
    }
}
