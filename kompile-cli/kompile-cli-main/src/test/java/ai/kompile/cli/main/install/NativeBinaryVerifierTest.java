/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.install;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class NativeBinaryVerifierTest {

    @TempDir
    Path temp;

    @Test
    void detectsElfMachoPeAndIgnoresScriptsAndJavaClassFiles() {
        assertEquals("linux-x86_64", NativeBinaryVerifier.detectPlatform(elfHeader(62)));
        assertEquals("linux-arm64", NativeBinaryVerifier.detectPlatform(elfHeader(183)));
        assertEquals("macosx-x86_64", NativeBinaryVerifier.detectPlatform(macho64LeHeader(0x01000007)));
        assertEquals("macosx-arm64", NativeBinaryVerifier.detectPlatform(macho64LeHeader(0x0100000C)));
        assertEquals("macosx-universal", NativeBinaryVerifier.detectPlatform(machoFatHeader(0x01000007, 0x0100000C)));
        assertEquals("windows-x86_64", NativeBinaryVerifier.detectPlatform(peHeader(0x8664)));
        assertEquals("windows-arm64", NativeBinaryVerifier.detectPlatform(peHeader(0xAA64)));

        // Shell scripts and Java .class files (0xCAFEBABE + version 65) must NOT be misclassified
        assertNull(NativeBinaryVerifier.detectPlatform("#!/usr/bin/env bash\necho hi\n".getBytes(StandardCharsets.UTF_8)));
        byte[] javaClass = new byte[]{
                (byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE,
                0x00, 0x00, 0x00, 0x41,
                0x00, 0x10, 0x0A, 0x00
        };
        assertNull(NativeBinaryVerifier.detectPlatform(javaClass));
    }

    @Test
    void universalMachoMatchesBothMacosArchesOnly() {
        assertTrue(NativeBinaryVerifier.platformMatches("macosx-universal", "macosx-arm64"));
        assertTrue(NativeBinaryVerifier.platformMatches("macosx-universal", "macosx-x86_64"));
        assertFalse(NativeBinaryVerifier.platformMatches("macosx-universal", "linux-x86_64"));
    }

    @Test
    void rejectsWrongArchNativeSharedLibInSinglePlatformJar() throws Exception {
        Path armJar = temp.resolve("mislabeled-linux-x86_64.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(armJar))) {
            jos.putNextEntry(new JarEntry("META-INF/MANIFEST.MF"));
            jos.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("org/bytedeco/openblas/linux-arm64/libjniopenblas.so"));
            jos.write(elfHeader(183));
            jos.closeEntry();
        }

        // Passes on linux-arm64
        NativeBinaryVerifier.VerificationSummary armOk =
                NativeBinaryVerifier.verifyArchiveNativeEntries(armJar, "linux-arm64");
        assertEquals(1, armOk.matchedEntries());
        assertEquals(0, armOk.mismatchedEntries());

        // Fails on linux-x86_64
        IOException ex = assertThrows(IOException.class, () ->
                NativeBinaryVerifier.verifyArchiveNativeEntries(armJar, "linux-x86_64"));
        assertTrue(ex.getMessage().contains("linux-arm64"), ex.getMessage());
        assertTrue(ex.getMessage().contains("linux-x86_64"), ex.getMessage());
    }

    @Test
    void allowsMultiPlatformFatJarWhenHostPlatformIsIncluded() throws Exception {
        Path fatJar = temp.resolve("multi-platform.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(fatJar))) {
            jos.putNextEntry(new JarEntry("native/linux-x86_64/libdemo.so"));
            jos.write(elfHeader(62));
            jos.closeEntry();
            jos.putNextEntry(new JarEntry("native/macosx-arm64/libdemo.dylib"));
            jos.write(macho64LeHeader(0x0100000C));
            jos.closeEntry();
        }

        NativeBinaryVerifier.VerificationSummary x64 =
                NativeBinaryVerifier.verifyArchiveNativeEntries(fatJar, "linux-x86_64");
        assertEquals(1, x64.matchedEntries());
        assertEquals(1, x64.mismatchedEntries());

        NativeBinaryVerifier.VerificationSummary mac =
                NativeBinaryVerifier.verifyArchiveNativeEntries(fatJar, "macosx-arm64");
        assertEquals(1, mac.matchedEntries());

        assertThrows(IOException.class, () ->
                NativeBinaryVerifier.verifyArchiveNativeEntries(fatJar, "windows-x86_64"));
    }

    @Test
    void rejectsWrongArchBinExecutableInsideDistributionZip() throws Exception {
        Path distZip = temp.resolve("kompile-dist-0.1.0-full-linux-x86_64.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(distZip))) {
            zos.putNextEntry(new ZipEntry("kompile/bin/kompile-chat.sh"));
            zos.write("#!/usr/bin/env bash\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("kompile/bin/kompile-chat"));
            zos.write(macho64LeHeader(0x0100000C));
            zos.closeEntry();
        }

        IOException ex = assertThrows(IOException.class, () ->
                NativeBinaryVerifier.verifyArchiveNativeEntries(distZip, "linux-x86_64"));
        assertTrue(ex.getMessage().contains("bin/kompile-chat"), ex.getMessage());
        assertTrue(ex.getMessage().contains("macosx-arm64"), ex.getMessage());
    }

    static byte[] elfHeader(int machine) {
        byte[] b = new byte[64];
        b[0] = 0x7F;
        b[1] = 'E';
        b[2] = 'L';
        b[3] = 'F';
        b[4] = 2; // 64-bit
        b[5] = 1; // little-endian
        b[18] = (byte) (machine & 0xFF);
        b[19] = (byte) ((machine >> 8) & 0xFF);
        return b;
    }

    static byte[] macho64LeHeader(int cpuType) {
        byte[] b = new byte[32];
        // MH_CIGAM_64 = 0xCFFAEDFE in big-endian byte order
        b[0] = (byte) 0xCF;
        b[1] = (byte) 0xFA;
        b[2] = (byte) 0xED;
        b[3] = (byte) 0xFE;
        b[4] = (byte) (cpuType & 0xFF);
        b[5] = (byte) ((cpuType >> 8) & 0xFF);
        b[6] = (byte) ((cpuType >> 16) & 0xFF);
        b[7] = (byte) ((cpuType >> 24) & 0xFF);
        return b;
    }

    static byte[] machoFatHeader(int... cpuTypes) {
        byte[] b = new byte[8 + cpuTypes.length * 20];
        b[0] = (byte) 0xCA;
        b[1] = (byte) 0xFE;
        b[2] = (byte) 0xBA;
        b[3] = (byte) 0xBE;
        int n = cpuTypes.length;
        b[4] = (byte) ((n >> 24) & 0xFF);
        b[5] = (byte) ((n >> 16) & 0xFF);
        b[6] = (byte) ((n >> 8) & 0xFF);
        b[7] = (byte) (n & 0xFF);
        for (int i = 0; i < n; i++) {
            int off = 8 + i * 20;
            int cpu = cpuTypes[i];
            b[off] = (byte) ((cpu >> 24) & 0xFF);
            b[off + 1] = (byte) ((cpu >> 16) & 0xFF);
            b[off + 2] = (byte) ((cpu >> 8) & 0xFF);
            b[off + 3] = (byte) (cpu & 0xFF);
        }
        return b;
    }

    static byte[] peHeader(int machine) {
        byte[] b = new byte[128];
        b[0] = 'M';
        b[1] = 'Z';
        int peOff = 0x40;
        b[0x3C] = (byte) peOff;
        b[peOff] = 'P';
        b[peOff + 1] = 'E';
        b[peOff + 2] = 0;
        b[peOff + 3] = 0;
        b[peOff + 4] = (byte) (machine & 0xFF);
        b[peOff + 5] = (byte) ((machine >> 8) & 0xFF);
        return b;
    }
}
