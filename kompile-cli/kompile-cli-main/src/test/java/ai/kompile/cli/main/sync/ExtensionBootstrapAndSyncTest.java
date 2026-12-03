/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.extensions.ExtensionCommand;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.process.ProcessExtensionSourceResolver;
import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ExtensionBootstrapAndSyncTest {

    private static final String DEMO_MANIFEST = """
            {
              "schemaVersion": 1,
              "apiVersion": 1,
              "id": "demo-ext",
              "version": "1.0.0",
              "timeoutSeconds": 30,
              "commands": {
                "demo-hello": { "kind": "executable", "path": "bin/demo.sh", "args": [] }
              }
            }
            """;

    @Test
    void installsProcessExtensionFromWrappedZipAndFileUrlWithSha256(@TempDir Path tempDir) throws Exception {
        Path zipPath = tempDir.resolve("demo-ext-1.0.0.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("demo-ext-1.0.0/extension.json"));
            zos.write(DEMO_MANIFEST.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("demo-ext-1.0.0/bin/demo.sh"));
            zos.write("#!/usr/bin/env sh\necho hi\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        String sha = SyncInventoryScanner.sha256(zipPath);

        ProcessExtensionStore store = new ProcessExtensionStore(tempDir.resolve("store"), new ObjectMapper());
        ExtensionCommand extCmd = new ExtensionCommand(
                () -> InstalledCliExtensions.discover(store, List.of()),
                () -> store);

        // 1. Wrong SHA-256 fails closed
        CommandLine badCli = new CommandLine(extCmd);
        badCli.setOut(new PrintWriter(new StringWriter(), true));
        badCli.setErr(new PrintWriter(new StringWriter(), true));
        int badRc = badCli.execute("install", zipPath.toString(),
                "--sha256", "0000000000000000000000000000000000000000000000000000000000000000");
        assertNotEquals(0, badRc);
        assertTrue(store.installed().isEmpty());

        // 2. Valid file:// URL + matching SHA-256 installs cleanly and restores executable bit
        StringWriter out = new StringWriter();
        CommandLine okCli = new CommandLine(extCmd);
        okCli.setOut(new PrintWriter(out, true));
        okCli.setErr(new PrintWriter(new StringWriter(), true));
        int okRc = okCli.execute("install", zipPath.toUri().toString(), "--sha256", sha);
        assertEquals(0, okRc, out.toString());
        assertEquals(1, store.installed().size());
        Path installedExec = store.installed().get(0).directory().resolve("bin/demo.sh");
        assertTrue(Files.isExecutable(installedExec), "Manifest-declared executable target must be executable");
    }

    @Test
    void rejectsZipSlipInExtensionArchive(@TempDir Path tempDir) throws Exception {
        Path badZip = tempDir.resolve("evil.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(badZip))) {
            zos.putNextEntry(new ZipEntry("../escape.txt"));
            zos.write("nope".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        assertThrows(Exception.class, () -> ProcessExtensionSourceResolver.resolve(badZip.toString(), null));
    }

    @Test
    void syncPreservesExtensionBinPayloadAndExecutableBitAndIncludesMcpServersConfig(@TempDir Path tempDir) throws Exception {
        Path sourceHome = tempDir.resolve("home-a");
        Path targetHome = tempDir.resolve("home-b");
        Files.createDirectories(sourceHome.resolve("config"));
        Files.writeString(sourceHome.resolve("config/mcp-servers.json"), "{\"mcpServers\":{}}", StandardCharsets.UTF_8);

        // Install a real process extension with a bin/ executable into sourceHome/extensions
        Path zipPath = tempDir.resolve("demo.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            zos.putNextEntry(new ZipEntry("extension.json"));
            zos.write(DEMO_MANIFEST.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("bin/demo.sh"));
            zos.write("#!/usr/bin/env sh\necho synced\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        ProcessExtensionStore sourceStore = new ProcessExtensionStore(sourceHome.resolve("extensions"), new ObjectMapper());
        try (var resolved = ProcessExtensionSourceResolver.resolve(zipPath.toString(), null)) {
            sourceStore.install(resolved.directory(), false);
        }

        // Scan inventory on sourceHome for config + extensions
        var inventory = SyncInventoryScanner.scan(sourceHome, List.of(SyncCatalog.CONFIG, SyncCatalog.EXTENSIONS));
        assertTrue(inventory.get(SyncCatalog.CONFIG).stream()
                .anyMatch(e -> "mcp-servers.json".equals(e.relativePath())),
                "config/mcp-servers.json must be synced under config");

        List<SyncEntry> extEntries = inventory.get(SyncCatalog.EXTENSIONS);
        SyncEntry binEntry = extEntries.stream()
                .filter(e -> e.relativePath().endsWith("bin/demo.sh"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected bin/demo.sh in extensions inventory: " + extEntries));
        assertTrue(binEntry.executable(), "bin/demo.sh must carry executable=true");

        // Wire round-trip via SyncProtocol preserves executable bit
        var wire = SyncProtocol.writeInventory(inventory);
        var parsed = SyncProtocol.parseInventory(wire);
        SyncEntry parsedBin = parsed.get(SyncCatalog.EXTENSIONS).stream()
                .filter(e -> e.relativePath().endsWith("bin/demo.sh"))
                .findFirst()
                .orElseThrow();
        assertTrue(parsedBin.executable(), "executable bit must survive SyncProtocol round-trip");

        // Write synced extension files into targetHome via SyncPaths
        SyncPaths sourcePaths = new SyncPaths(sourceHome, SyncScope.GLOBAL, tempDir.resolve("user-a"));
        SyncPaths targetPaths = new SyncPaths(targetHome, SyncScope.GLOBAL, tempDir.resolve("user-b"));
        for (SyncEntry entry : parsed.get(SyncCatalog.EXTENSIONS)) {
            targetPaths.write(entry, sourcePaths.read(entry));
        }

        // Target ProcessExtensionStore validates and loads the synced extension cleanly
        ProcessExtensionStore targetStore = new ProcessExtensionStore(targetHome.resolve("extensions"), new ObjectMapper());
        var targetInstalled = targetStore.installed();
        assertEquals(1, targetInstalled.size());
        assertEquals("demo-ext", targetInstalled.get(0).manifest().id());
        assertTrue(Files.isExecutable(targetInstalled.get(0).directory().resolve("bin/demo.sh")));
    }
}
