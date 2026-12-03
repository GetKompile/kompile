/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.install.InstallDistribution;
import ai.kompile.cli.main.install.InstallLocalRuntime;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SlimHarnessBootstrapAuditTest {

    @Test
    void installSubcommandsIncludeLocalRuntimeAndDistribution() {
        CommandLine cli = new CommandLine(new MainCommand());
        CommandLine install = cli.getSubcommands().get("install");
        assertNotNull(install);
        assertNotNull(install.getSubcommands().get("local-runtime"));
        assertNotNull(install.getSubcommands().get("kompile-local-runtime"));
        assertNotNull(install.getSubcommands().get("distribution"));
        assertNotNull(install.getSubcommands().get("full"));
        assertNotNull(install.getSubcommands().get("upgrade"));
    }

    @Test
    void installLocalRuntimeStagesFromLocalJarAndOverlayZip(@TempDir Path tempDir) throws Exception {
        Path installRoot = tempDir.resolve("install");
        Path fakeJar = tempDir.resolve("kompile-local-runtime-0.1.0-SNAPSHOT-shaded.jar");
        writeMinimalJar(fakeJar);

        int rc = new CommandLine(new InstallLocalRuntime())
                .execute("--local", fakeJar.toString(), "--dir", installRoot.toString());
        assertEquals(0, rc);
        assertTrue(Files.isRegularFile(installRoot.resolve("lib/kompile-local-runtime.jar")));

        Path installRoot2 = tempDir.resolve("install-zip");
        Path overlayZip = tempDir.resolve("kompile-dist-0.1.0-SNAPSHOT-local-runtime-linux-x86_64.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(overlayZip))) {
            zos.putNextEntry(new ZipEntry("kompile-dist-0.1.0-SNAPSHOT-local-runtime-linux-x86_64/lib/kompile-local-runtime.jar"));
            zos.write(Files.readAllBytes(fakeJar));
            zos.closeEntry();
        }
        int rcZip = new CommandLine(new InstallLocalRuntime())
                .execute("--local", overlayZip.toString(), "--dir", installRoot2.toString());
        assertEquals(0, rcZip);
        assertTrue(Files.isRegularFile(installRoot2.resolve("lib/kompile-local-runtime.jar")));
    }

    @Test
    void updateCommandAcceptsPlatformNeutralCliHarnessMetadata(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve(".dist-info.json"), """
                {
                  "version": "0.1.0-SNAPSHOT",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any",
                  "components": {
                    "cli": { "present": true, "native": false, "jar": true },
                    "chat-harness": { "present": true, "native": false, "jar": true },
                    "local-runtime": { "present": false, "native": false, "jar": false }
                  }
                }
                """, StandardCharsets.UTF_8);

        var installed = UpdateCommand.readInstalledDistribution(
                tempDir, "macosx-arm64", JsonUtils.newStandardMapper());
        assertEquals("cli-harness", installed.variant());
        assertEquals("any", installed.platform());
        assertEquals("cli-harness-any", installed.distributionClassifier());
    }

    @Test
    void doctorChecksChatHarnessRequiredAndLocalRuntimeOptionalOnCliHarness(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve(".dist-info.json"), """
                {
                  "version": "0.1.0-SNAPSHOT",
                  "variant": "cli-harness",
                  "platform": "any",
                  "backendProfile": "none",
                  "distributionClassifier": "cli-harness-any",
                  "components": {
                    "cli": { "present": true, "native": false, "jar": true },
                    "chat-harness": { "present": true, "native": false, "jar": true },
                    "local-runtime": { "present": false, "native": false, "jar": false }
                  }
                }
                """, StandardCharsets.UTF_8);

        var contract = DoctorCommand.distributionComponentContract(tempDir);
        assertEquals("cli-harness", contract.variant());
        assertTrue(contract.required().contains(ComponentRegistry.KOMPILE_APP_CHAT_HARNESS));
        assertTrue(contract.optional().contains(ComponentRegistry.KOMPILE_LOCAL_RUNTIME));
    }

    @Test
    void defaultGithubRepoMatchesGetKompile() {
        ComponentRegistry registry = new ComponentRegistry();
        String url = registry.resolveDownloadUrl(ComponentRegistry.KOMPILE_LOCAL_RUNTIME,
                ComponentRegistry.ReleaseSource.GITHUB_RELEASES);
        assertTrue(url.contains("github.com/GetKompile/kompile/"), "Unexpected URL: " + url);
    }

    @Test
    void infersVersionFromDistributionArchiveName() {
        assertEquals("0.1.0-SNAPSHOT",
                InstallDistribution.inferVersionFromArchiveName(
                        "kompile-dist-0.1.0-SNAPSHOT-full-linux-x86_64.zip", "full"));
        assertEquals("1.2.3",
                InstallDistribution.inferVersionFromArchiveName(
                        "kompile-dist-1.2.3-cli-harness-any.zip", "cli-harness"));
    }

    @Test
    void doctorCheckExtensionsReportsHealthyAndCorruptStores(@TempDir Path tempDir) throws Exception {
        Path extDir = tempDir.resolve("extensions");
        var store = new ai.kompile.cli.main.extensions.process.ProcessExtensionStore(
                extDir, JsonUtils.newStandardMapper());
        DoctorCommand doctor = new DoctorCommand();

        var emptyResults = doctor.checkExtensions(store);
        assertEquals(1, emptyResults.size());
        assertEquals(DoctorCommand.Status.OK, emptyResults.get(0).status());

        Files.createDirectories(extDir);
        Files.writeString(extDir.resolve("installed.json"), "{not-valid-json", StandardCharsets.UTF_8);
        var corruptResults = doctor.checkExtensions(store);
        assertEquals(1, corruptResults.size());
        assertEquals(DoctorCommand.Status.WARN, corruptResults.get(0).status());
        assertNotNull(corruptResults.get(0).fix());
    }

    private static void writeMinimalJar(Path jarPath) throws Exception {
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
    }
}
