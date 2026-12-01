/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.extensions.process;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves a trusted process-extension install source from a local directory,
 * a local {@code .zip} archive, or an {@code https://} / {@code file://} URL
 * pointing to a {@code .zip} archive.
 *
 * <p>Enforces strict archive bounds (entry count, uncompressed size, no path traversal,
 * no symlinks), optional SHA-256 verification, single top-level directory unwrapping,
 * and executable-bit restoration for manifest-declared {@code kind: "executable"} targets.</p>
 */
public final class ProcessExtensionSourceResolver {

    private static final int MAX_ENTRIES = 4096;
    private static final long MAX_BYTES = 512L * 1024 * 1024;
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    public record ResolvedPackage(Path directory, Path tempRoot) implements AutoCloseable {
        @Override
        public void close() {
            if (tempRoot != null) {
                deleteQuietly(tempRoot);
            }
        }
    }

    private ProcessExtensionSourceResolver() {
    }

    public static ResolvedPackage resolve(String source, String expectedSha256) throws IOException, InterruptedException {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Extension source (directory, .zip file, or https:// URL) is required");
        }
        String trimmed = source.trim();
        String normalizedSha = normalizeSha256(expectedSha256);

        if (isRemoteOrFileUrl(trimmed)) {
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ("file".equals(scheme)) {
                Path filePath = Path.of(uri).toAbsolutePath().normalize();
                return resolveLocalPath(filePath, normalizedSha);
            }
            if (!"https".equals(scheme)) {
                throw new IllegalArgumentException("Extension URL must use https:// or file:// (got: " + scheme + ")");
            }
            Path tempRoot = createTempRoot();
            try {
                Path downloadedZip = tempRoot.resolve("extension.zip");
                downloadHttps(uri, downloadedZip);
                verifySha256IfPresent(downloadedZip, normalizedSha);
                Path extracted = extractZip(downloadedZip, tempRoot.resolve("extracted"));
                return new ResolvedPackage(extracted, tempRoot);
            } catch (IOException | RuntimeException | InterruptedException e) {
                deleteQuietly(tempRoot);
                throw e;
            }
        }

        Path localPath = Path.of(trimmed).toAbsolutePath().normalize();
        return resolveLocalPath(localPath, normalizedSha);
    }

    private static ResolvedPackage resolveLocalPath(Path localPath, String expectedSha256) throws IOException {
        ProcessExtensionManifest.noSymlinks(localPath);
        if (Files.isDirectory(localPath, LinkOption.NOFOLLOW_LINKS)) {
            if (expectedSha256 != null) {
                throw new IllegalArgumentException("--sha256 is supported for .zip files and URLs, not unpacked directories");
            }
            return new ResolvedPackage(localPath, null);
        }
        if (Files.isRegularFile(localPath, LinkOption.NOFOLLOW_LINKS)
                && localPath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            verifySha256IfPresent(localPath, expectedSha256);
            Path tempRoot = createTempRoot();
            try {
                Path extracted = extractZip(localPath, tempRoot.resolve("extracted"));
                return new ResolvedPackage(extracted, tempRoot);
            } catch (IOException | RuntimeException e) {
                deleteQuietly(tempRoot);
                throw e;
            }
        }
        throw new IOException("Extension source must be a local directory, a .zip archive, or an https:// URL: " + localPath);
    }

    private static boolean isRemoteOrFileUrl(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("file://");
    }

    private static String normalizeSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (!SHA256_HEX.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid --sha256 digest (expected 64 hex characters): " + raw);
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static Path createTempRoot() throws IOException {
        return SessionTmpPaths.createTempDirectory("kompile-ext-install-");
    }

    private static void downloadHttps(URI uri, Path target) throws IOException, InterruptedException {
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(120))
                .GET()
                .build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            try (InputStream ignored = response.body()) {
                throw new IOException("Extension download failed with HTTP " + response.statusCode() + ": " + uri);
            }
        }
        long total = 0;
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[16_384];
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_BYTES) {
                    throw new IOException("Downloaded extension archive exceeds 512 MiB limit: " + uri);
                }
                out.write(buf, 0, read);
            }
        }
    }

    private static void verifySha256IfPresent(Path file, String expected) throws IOException {
        if (expected == null) {
            return;
        }
        String actual = sha256(file);
        if (!expected.equals(actual)) {
            throw new IOException("Extension archive SHA-256 mismatch: expected " + expected + ", got " + actual);
        }
    }

    static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buf = new byte[16_384];
            int read;
            while ((read = in.read(buf)) >= 0) {
                digest.update(buf, 0, read);
            }
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest.digest()) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static Path extractZip(Path zipPath, Path destDir) throws IOException {
        Files.createDirectories(destDir);
        int entryCount = 0;
        long totalBytes = 0;
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                entryCount++;
                if (entryCount > MAX_ENTRIES) {
                    throw new IOException("Extension archive exceeds maximum entry count (" + MAX_ENTRIES + ")");
                }
                String rawName = entry.getName().replace('\\', '/');
                if (rawName.isEmpty() || rawName.startsWith("/") || rawName.contains(":")) {
                    throw new IOException("Unsafe ZIP entry path: " + entry.getName());
                }
                for (String segment : rawName.split("/")) {
                    if ("..".equals(segment) || ".".equals(segment)) {
                        throw new IOException("Unsafe ZIP entry path: " + entry.getName());
                    }
                }
                Path target = destDir.resolve(rawName).normalize();
                if (!target.startsWith(destDir)) {
                    throw new IOException("ZIP entry escapes extraction root: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(target);
                    continue;
                }
                Files.createDirectories(target.getParent());
                try (InputStream in = zip.getInputStream(entry); OutputStream out = Files.newOutputStream(target)) {
                    byte[] buf = new byte[16_384];
                    int read;
                    while ((read = in.read(buf)) >= 0) {
                        totalBytes += read;
                        if (totalBytes > MAX_BYTES) {
                            throw new IOException("Extracted extension archive exceeds 512 MiB limit");
                        }
                        out.write(buf, 0, read);
                    }
                }
            }
        }
        Path packageRoot = unwrapSingleRootDir(destDir);
        restoreManifestExecutablePermissions(packageRoot);
        return packageRoot;
    }

    private static Path unwrapSingleRootDir(Path destDir) throws IOException {
        if (Files.isRegularFile(destDir.resolve("extension.json"), LinkOption.NOFOLLOW_LINKS)) {
            return destDir;
        }
        List<Path> children;
        try (var stream = Files.list(destDir)) {
            children = stream.toList();
        }
        if (children.size() == 1 && Files.isDirectory(children.get(0), LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(children.get(0).resolve("extension.json"), LinkOption.NOFOLLOW_LINKS)) {
            return children.get(0);
        }
        return destDir;
    }

    /**
     * ZIP entries written via JDK ZipOutputStream or Windows tools lose POSIX mode bits.
     * Mark only the manifest-declared {@code kind: "executable"} targets executable on POSIX.
     */
    private static void restoreManifestExecutablePermissions(Path packageRoot) throws IOException {
        Path manifestPath = packageRoot.resolve("extension.json");
        if (!Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS) || Files.size(manifestPath) > 1_048_576) {
            return;
        }
        boolean posix;
        try {
            posix = Files.getFileStore(packageRoot).supportsFileAttributeView("posix");
        } catch (IOException e) {
            return;
        }
        if (!posix) {
            return;
        }
        ProcessExtensionManifest manifest;
        try (InputStream in = Files.newInputStream(manifestPath, LinkOption.NOFOLLOW_LINKS)) {
            manifest = ProcessExtensionManifest.parse(new ObjectMapper().readTree(in));
        } catch (IllegalArgumentException ignored) {
            // Defer schema error reporting to the caller's normal manifest validation.
            return;
        }
        for (ProcessExtensionManifest.Launch launch : manifest.commands().values()) {
            markExecutableIfNeeded(packageRoot, launch);
        }
        if (manifest.mcp().isPresent()) {
            markExecutableIfNeeded(packageRoot, manifest.mcp().get());
        }
    }

    private static void markExecutableIfNeeded(Path packageRoot, ProcessExtensionManifest.Launch launch) throws IOException {
        if (!"executable".equals(launch.kind())) {
            return;
        }
        Path target = ProcessExtensionManifest.checkedFile(packageRoot, launch.path());
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwx------"));
        }
    }

    private static void deleteQuietly(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
    }
}
