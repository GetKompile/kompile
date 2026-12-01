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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Lightweight, zero-dependency executable and native library header verifier.
 *
 * <p>Inspects ELF, Mach-O (64-bit and universal/fat), and PE/COFF headers so mislabeled
 * native distributions, local-runtime overlays, and backend libraries are rejected before
 * staging onto an incompatible OS or CPU architecture.</p>
 */
public final class NativeBinaryVerifier {

    private static final int HEADER_PROBE_BYTES = 4096;

    // ELF constants
    private static final int ELF_MACHINE_X86 = 3;
    private static final int ELF_MACHINE_ARM = 40;
    private static final int ELF_MACHINE_X86_64 = 62;
    private static final int ELF_MACHINE_AARCH64 = 183;

    // Mach-O constants
    private static final int MACHO_CPU_X86_64 = 0x01000007;
    private static final int MACHO_CPU_ARM64 = 0x0100000C;
    private static final int MACHO_FAT_MAGIC_BE = 0xCAFEBABE;
    private static final int MACHO_FAT_CIGAM_LE = 0xBEBAFECA;
    private static final int MACHO_FAT64_MAGIC_BE = 0xCAFEBABF;
    private static final int MACHO_FAT64_CIGAM_LE = 0xBFBAFECA;
    private static final int MACHO_MH_MAGIC_64_BE = 0xFEEDFACF;
    private static final int MACHO_MH_CIGAM_64_LE = 0xCFFAEDFE;

    // PE/COFF constants
    private static final int PE_MACHINE_X86 = 0x014C;
    private static final int PE_MACHINE_X86_64 = 0x8664;
    private static final int PE_MACHINE_ARM64 = 0xAA64;

    private NativeBinaryVerifier() { }

    public record VerificationSummary(
            int nativeEntriesInspected,
            int matchedEntries,
            int mismatchedEntries,
            Set<String> detectedPlatforms) {
    }

    /**
     * Detects the target platform ({@code linux-x86_64}, {@code linux-arm64}, {@code macosx-x86_64},
     * {@code macosx-arm64}, {@code macosx-universal}, {@code windows-x86_64}, {@code windows-arm64})
     * from a binary's leading bytes, or returns {@code null} for scripts / non-native files.
     */
    public static String detectPlatform(byte[] header) {
        if (header == null || header.length < 4) {
            return null;
        }
        // Shell/batch scripts start with '#!'
        if (header[0] == '#' && header[1] == '!') {
            return null;
        }
        // ELF: 0x7F 'E' 'L' 'F'
        if (header[0] == 0x7F && header[1] == 'E' && header[2] == 'L' && header[3] == 'F') {
            return detectElfPlatform(header);
        }
        int magicBe = readIntBe(header, 0);
        // Mach-O 64-bit
        if (magicBe == MACHO_MH_MAGIC_64_BE && header.length >= 8) {
            return mapMachoCpu(readIntBe(header, 4));
        }
        if (magicBe == MACHO_MH_CIGAM_64_LE && header.length >= 8) {
            return mapMachoCpu(readIntLe(header, 4));
        }
        // Mach-O Universal / Fat (carefully distinguish 0xCAFEBABE from Java .class files)
        if ((magicBe == MACHO_FAT_MAGIC_BE || magicBe == MACHO_FAT_CIGAM_LE
                || magicBe == MACHO_FAT64_MAGIC_BE || magicBe == MACHO_FAT64_CIGAM_LE)
                && header.length >= 8) {
            return detectMachoFatPlatform(header, magicBe);
        }
        // PE/COFF: 'M' 'Z'
        if (header[0] == 'M' && header[1] == 'Z') {
            return detectPePlatform(header);
        }
        return null;
    }

    /** Returns {@code true} when {@code detectedPlatform} can run on {@code expectedPlatform}. */
    public static boolean platformMatches(String detectedPlatform, String expectedPlatform) {
        if (detectedPlatform == null || detectedPlatform.isBlank()) {
            return true;
        }
        if (expectedPlatform == null || expectedPlatform.isBlank() || "any".equalsIgnoreCase(expectedPlatform.trim())) {
            return true;
        }
        String exp = expectedPlatform.trim().toLowerCase(Locale.ROOT);
        String det = detectedPlatform.trim().toLowerCase(Locale.ROOT);
        if ("macosx-universal".equals(det)) {
            return exp.startsWith("macosx-");
        }
        return det.equals(exp);
    }

    /** Verifies a standalone native executable or shared library against {@code expectedPlatform}. */
    public static String verifyNativeFile(Path file, String expectedPlatform) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            throw new IOException("Native file not found: " + file);
        }
        byte[] header = readLeadingBytes(file);
        String detected = detectPlatform(header);
        if (detected != null && !platformMatches(detected, expectedPlatform)) {
            throw new IOException("Native binary '" + file.getFileName() + "' targets " + detected
                    + ", incompatible with host platform " + expectedPlatform + ".");
        }
        return detected;
    }

    /**
     * Verifies a ZIP/JAR archive only when the file begins with the standard ZIP local-file-header
     * signature ({@code PK\x03\x04}); returns {@code null} for non-ZIP files.
     */
    public static VerificationSummary verifyArchiveIfZip(Path file, String expectedPlatform) throws IOException {
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        byte[] magic = new byte[4];
        try (InputStream in = Files.newInputStream(file)) {
            if (in.read(magic) < 4) {
                return null;
            }
        }
        if (magic[0] == 'P' && magic[1] == 'K' && magic[2] == 0x03 && magic[3] == 0x04) {
            return verifyArchiveNativeEntries(file, expectedPlatform);
        }
        return null;
    }

    /**
     * Verifies native executables under {@code bin/} and native shared libraries ({@code .so},
     * {@code .dylib}, {@code .dll}, {@code .jnilib}) inside a {@code .jar} or {@code .zip} archive.
     *
     * <p>Every native executable under {@code bin/} must match {@code expectedPlatform}.
     * Shared libraries support multi-platform fat JARs (passing if at least one native library
     * matches {@code expectedPlatform}, and failing if all native libraries target other platforms).</p>
     */
    public static VerificationSummary verifyArchiveNativeEntries(Path archive, String expectedPlatform) throws IOException {
        if (archive == null || !Files.isRegularFile(archive)) {
            throw new IOException("Archive not found: " + archive);
        }
        int inspected = 0;
        int matchedLibs = 0;
        int mismatchedLibs = 0;
        String firstMismatchLib = null;
        String firstMismatchPlatform = null;
        Set<String> detectedPlatforms = new LinkedHashSet<>();

        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String entryName = entry.getName().replace('\\', '/');
                boolean isBinCandidate = isBinExecutableCandidate(entryName);
                boolean isSharedLib = isNativeSharedLibraryName(entryName);
                if (!isBinCandidate && !isSharedLib) {
                    continue;
                }
                byte[] header;
                try (InputStream in = zip.getInputStream(entry)) {
                    header = readLeadingBytes(in);
                }
                String detected = detectPlatform(header);
                if (detected == null) {
                    continue;
                }
                inspected++;
                detectedPlatforms.add(detected);
                boolean ok = platformMatches(detected, expectedPlatform);
                if (isBinCandidate && !ok) {
                    throw new IOException("Archive '" + archive.getFileName() + "' contains native executable '"
                            + entryName + "' for " + detected + ", incompatible with host platform "
                            + expectedPlatform + ".");
                }
                if (isSharedLib) {
                    if (ok) {
                        matchedLibs++;
                    } else {
                        mismatchedLibs++;
                        if (firstMismatchLib == null) {
                            firstMismatchLib = entryName;
                            firstMismatchPlatform = detected;
                        }
                    }
                }
            }
        }

        if (matchedLibs == 0 && mismatchedLibs > 0) {
            throw new IOException("Archive '" + archive.getFileName() + "' contains native libraries for "
                    + String.join(", ", detectedPlatforms)
                    + " (e.g. '" + firstMismatchLib + "' -> " + firstMismatchPlatform
                    + "), none compatible with host platform " + expectedPlatform + ".");
        }
        return new VerificationSummary(inspected, matchedLibs, mismatchedLibs, Set.copyOf(detectedPlatforms));
    }

    public static boolean isNativeSharedLibraryName(String entryName) {
        String lower = leafName(entryName).toLowerCase(Locale.ROOT);
        if (lower.endsWith(".so") || lower.endsWith(".dylib") || lower.endsWith(".dll") || lower.endsWith(".jnilib")) {
            return true;
        }
        int soIdx = lower.indexOf(".so.");
        return soIdx > 0 && soIdx + 4 < lower.length() && Character.isDigit(lower.charAt(soIdx + 4));
    }

    public static boolean isBinExecutableCandidate(String entryName) {
        String norm = entryName.startsWith("/") ? entryName.substring(1) : entryName;
        int binIdx = norm.equals("bin") ? -1 : (norm.startsWith("bin/") ? 0 : norm.indexOf("/bin/"));
        if (binIdx < 0) {
            return false;
        }
        String afterBin = norm.startsWith("bin/") ? norm.substring(4) : norm.substring(binIdx + 5);
        if (afterBin.isEmpty() || afterBin.contains("/")) {
            return false;
        }
        String lower = afterBin.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sh") || lower.endsWith(".cmd") || lower.endsWith(".bat")
                || lower.endsWith(".ps1") || lower.endsWith(".txt") || lower.endsWith(".json")
                || lower.endsWith(".md") || lower.endsWith(".properties") || lower.endsWith(".xml")) {
            return false;
        }
        return true;
    }

    private static String detectElfPlatform(byte[] header) {
        if (header.length < 20) {
            return null;
        }
        int eiData = header[5] & 0xFF;
        int machine;
        if (eiData == 2) {
            machine = ((header[18] & 0xFF) << 8) | (header[19] & 0xFF);
        } else {
            machine = (header[18] & 0xFF) | ((header[19] & 0xFF) << 8);
        }
        return switch (machine) {
            case ELF_MACHINE_X86_64 -> "linux-x86_64";
            case ELF_MACHINE_AARCH64 -> "linux-arm64";
            case ELF_MACHINE_X86 -> "linux-x86";
            case ELF_MACHINE_ARM -> "linux-arm";
            default -> "linux-unknown";
        };
    }

    private static String detectMachoFatPlatform(byte[] header, int magicBe) {
        boolean bigEndian = (magicBe == MACHO_FAT_MAGIC_BE || magicBe == MACHO_FAT64_MAGIC_BE);
        boolean fat64 = (magicBe == MACHO_FAT64_MAGIC_BE || magicBe == MACHO_FAT64_CIGAM_LE);
        int archCount = bigEndian ? readIntBe(header, 4) : readIntLe(header, 4);
        // Java .class files also begin with 0xCAFEBABE, where bytes 4..7 hold minor/major version (>= 45).
        if (archCount < 1 || archCount > 20) {
            return null;
        }
        int entryStride = fat64 ? 32 : 20;
        if (header.length < 8 + archCount * entryStride) {
            return null;
        }
        boolean hasX64 = false;
        boolean hasArm64 = false;
        for (int i = 0; i < archCount; i++) {
            int offset = 8 + i * entryStride;
            int cpuType = bigEndian ? readIntBe(header, offset) : readIntLe(header, offset);
            if (cpuType == MACHO_CPU_X86_64) {
                hasX64 = true;
            } else if (cpuType == MACHO_CPU_ARM64) {
                hasArm64 = true;
            }
        }
        if (hasX64 && hasArm64) {
            return "macosx-universal";
        }
        if (hasArm64) {
            return "macosx-arm64";
        }
        if (hasX64) {
            return "macosx-x86_64";
        }
        return "macosx-unknown";
    }

    private static String mapMachoCpu(int cpuType) {
        return switch (cpuType) {
            case MACHO_CPU_X86_64 -> "macosx-x86_64";
            case MACHO_CPU_ARM64 -> "macosx-arm64";
            default -> "macosx-unknown";
        };
    }

    private static String detectPePlatform(byte[] header) {
        if (header.length < 64) {
            return null;
        }
        int peOffset = readIntLe(header, 0x3C);
        if (peOffset < 0 || peOffset + 6 > header.length) {
            return null;
        }
        if (header[peOffset] != 'P' || header[peOffset + 1] != 'E'
                || header[peOffset + 2] != 0 || header[peOffset + 3] != 0) {
            return null;
        }
        int machine = (header[peOffset + 4] & 0xFF) | ((header[peOffset + 5] & 0xFF) << 8);
        return switch (machine) {
            case PE_MACHINE_X86_64 -> "windows-x86_64";
            case PE_MACHINE_ARM64 -> "windows-arm64";
            case PE_MACHINE_X86 -> "windows-x86";
            default -> "windows-unknown";
        };
    }

    private static byte[] readLeadingBytes(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return readLeadingBytes(in);
        }
    }

    private static byte[] readLeadingBytes(InputStream in) throws IOException {
        byte[] buf = new byte[HEADER_PROBE_BYTES];
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        if (total == buf.length) {
            return buf;
        }
        byte[] exact = new byte[total];
        System.arraycopy(buf, 0, exact, 0, total);
        return exact;
    }

    private static int readIntBe(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static int readIntLe(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static String leafName(String path) {
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }
}
