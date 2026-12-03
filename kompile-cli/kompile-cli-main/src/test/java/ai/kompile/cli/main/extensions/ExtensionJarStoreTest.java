/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.extensions;

import ai.kompile.cli.main.extensions.process.ProcessExtensionStore;
import ai.kompile.cli.plugin.api.CliExtensionCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExtensionJarStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void installsValidSpiJarWithSha256AndRemovesByFilenameStemAndProvider() throws Exception {
        Path extensionsRoot = tempDir.resolve("extensions");
        Path sourceJar = createSpiJar(tempDir.resolve("acme-ext-1.0.0.jar"),
                "com.example.AcmeExtension", true);
        String digest = ExtensionJarStore.sha256(sourceJar);

        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cmd = extensionCommand(extensionsRoot, out, err);

        assertEquals(0, cmd.execute("install", sourceJar.toString(), "--sha256", digest));
        assertTrue(out.toString().contains("Installed extension JAR acme-ext-1.0.0.jar"));
        assertTrue(out.toString().contains("com.example.AcmeExtension"));
        assertTrue(Files.isRegularFile(extensionsRoot.resolve("jars/acme-ext-1.0.0.jar")));

        // Duplicate install without --replace fails
        StringWriter dupErr = new StringWriter();
        assertTrue(extensionCommand(extensionsRoot, new StringWriter(), dupErr)
                .execute("install", sourceJar.toString()) != 0);

        // Install with --replace succeeds
        assertEquals(0, extensionCommand(extensionsRoot, new StringWriter(), new StringWriter())
                .execute("install", sourceJar.toString(), "--replace"));

        // Remove by filename stem
        StringWriter removeOut = new StringWriter();
        assertEquals(0, extensionCommand(extensionsRoot, removeOut, new StringWriter())
                .execute("remove", "acme-ext-1.0.0"));
        assertTrue(removeOut.toString().contains("Removed extension JAR acme-ext-1.0.0.jar"));
        assertFalse(Files.exists(extensionsRoot.resolve("jars/acme-ext-1.0.0.jar")));

        // Re-install and remove by exact provider FQCN
        assertEquals(0, extensionCommand(extensionsRoot, new StringWriter(), new StringWriter())
                .execute("install", sourceJar.toString()));
        assertEquals(0, extensionCommand(extensionsRoot, new StringWriter(), new StringWriter())
                .execute("remove", "com.example.AcmeExtension"));
        assertFalse(Files.exists(extensionsRoot.resolve("jars/acme-ext-1.0.0.jar")));

        // Removing again returns exit code 2
        assertEquals(2, extensionCommand(extensionsRoot, new StringWriter(), new StringWriter())
                .execute("remove", "acme-ext-1.0.0.jar"));
    }

    @Test
    void rejectsNonSpiJarAndMissingProviderClassAndBadSha256() throws Exception {
        ExtensionJarStore store = new ExtensionJarStore(tempDir.resolve("extensions"));

        Path nonSpiJar = createSpiJar(tempDir.resolve("plain-1.0.0.jar"), null, false);
        IllegalArgumentException noSpi = assertThrows(IllegalArgumentException.class,
                () -> store.install(nonSpiJar.toString(), null, false));
        assertTrue(noSpi.getMessage().contains(ExtensionJarStore.SERVICE_RESOURCE));

        Path missingClassJar = createSpiJar(tempDir.resolve("missing-class-1.0.0.jar"),
                "com.example.MissingExtension", false);
        IllegalArgumentException missingClass = assertThrows(IllegalArgumentException.class,
                () -> store.install(missingClassJar.toString(), null, false));
        assertTrue(missingClass.getMessage().contains("com/example/MissingExtension.class"));

        Path validJar = createSpiJar(tempDir.resolve("good-1.0.0.jar"),
                "com.example.GoodExtension", true);
        IOException badSha = assertThrows(IOException.class,
                () -> store.install(validJar.toString(), "0".repeat(64), false));
        assertTrue(badSha.getMessage().contains("SHA-256 mismatch"));
        assertTrue(store.listJars().isEmpty());
    }

    private static CommandLine extensionCommand(Path extensionsRoot, StringWriter out, StringWriter err) {
        CliExtensionCatalog emptyCatalog = new CliExtensionCatalog(List.of(), Set.of());
        ProcessExtensionStore processStore = new ProcessExtensionStore(extensionsRoot, new ObjectMapper());
        ExtensionJarStore jarStore = new ExtensionJarStore(extensionsRoot);
        return new CommandLine(new ExtensionCommand(() -> emptyCatalog, () -> processStore, () -> jarStore))
                .setOut(new PrintWriter(out, true))
                .setErr(new PrintWriter(err, true));
    }

    private static Path createSpiJar(Path target, String providerClass, boolean includeClassEntry) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(target))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();

            if (providerClass != null) {
                jos.putNextEntry(new JarEntry(ExtensionJarStore.SERVICE_RESOURCE));
                jos.write(("# test provider\n" + providerClass + "\n").getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
                if (includeClassEntry) {
                    jos.putNextEntry(new JarEntry(providerClass.replace('.', '/') + ".class"));
                    jos.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
                    jos.closeEntry();
                }
            }
        }
        return target;
    }
}
