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

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.gc.SessionTmpPaths;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Manages drop-in physical {@code CliExtension} SPI JAR files under {@code ~/.kompile/extensions/jars/}.
 *
 * <p>Validates JAR integrity, optional SHA-256 digest, and {@code META-INF/services/ai.kompile.cli.plugin.api.CliExtension}
 * declarations purely statically — no bytecode is loaded or executed during installation.</p>
 */
public final class ExtensionJarStore {

    public static final String SERVICE_RESOURCE =
            "META-INF/services/ai.kompile.cli.plugin.api.CliExtension";

    private static final long MAX_JAR_BYTES = 512L * 1024 * 1024;
    private static final int MAX_JAR_ENTRIES = 65_536;
    private static final Pattern SAFE_JAR_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.jar");
    private static final Pattern PROVIDER_CLASS = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$.]*");
    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    private final Path jarsDirectory;

    public record InstalledJar(String fileName, Path path, List<String> providers, String sha256) { }

    public ExtensionJarStore(Path extensionsRoot) {
        this.jarsDirectory = Objects.requireNonNull(extensionsRoot, "extensionsRoot")
                .toAbsolutePath().normalize().resolve("jars");
    }

    public Path jarsDirectory() {
        return jarsDirectory;
    }

    /** True when the given CLI source string targets a physical {@code .jar} file or URL. */
    public static boolean isJarSource(String source) {
        if (source == null || source.isBlank()) {
            return false;
        }
        String trimmed = source.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("file://")) {
            try {
                String path = URI.create(trimmed).getPath();
                return path != null && path.toLowerCase(Locale.ROOT).endsWith(".jar");
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return lower.endsWith(".jar");
    }

    /**
     * Validate and install a physical SPI {@code .jar} from a local path, {@code file://} URL,
     * or {@code https://} URL into {@code <extensionsRoot>/jars/}.
     */
    public InstalledJar install(String source, String expectedSha256, boolean replace)
            throws IOException, InterruptedException {
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Extension JAR path or URL is required");
        }
        String normalizedSha = normalizeSha256(expectedSha256);
        String trimmed = source.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);

        Path tempRoot = null;
        try {
            Path resolvedJar;
            String fileName;
            if (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("file://")) {
                URI uri = URI.create(trimmed);
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if ("file".equals(scheme)) {
                    resolvedJar = Path.of(uri).toAbsolutePath().normalize();
                    fileName = resolvedJar.getFileName().toString();
                } else if ("https".equals(scheme)) {
                    String urlPath = uri.getPath();
                    fileName = urlPath == null ? "" : Path.of(urlPath).getFileName().toString();
                    validateJarFileName(fileName);
                    tempRoot = SessionTmpPaths.createTempDirectory("kompile-ext-jar-");
                    resolvedJar = tempRoot.resolve(fileName);
                    downloadHttps(uri, resolvedJar);
                } else {
                    throw new IllegalArgumentException("Extension JAR URL must use https:// or file:// (got: " + scheme + ")");
                }
            } else {
                resolvedJar = Path.of(trimmed).toAbsolutePath().normalize();
                fileName = resolvedJar.getFileName() == null ? "" : resolvedJar.getFileName().toString();
            }

            validateJarFileName(fileName);
            SafePaths.requireNoUntrustedSymlinks(resolvedJar, "Extension JAR path contains a symbolic link");
            if (!Files.isRegularFile(resolvedJar, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Extension JAR is not a regular file: " + resolvedJar);
            }
            long size = Files.size(resolvedJar);
            if (size <= 0 || size > MAX_JAR_BYTES) {
                throw new IOException("Extension JAR size must be between 1 byte and 512 MiB: " + resolvedJar);
            }

            String actualSha = sha256(resolvedJar);
            if (normalizedSha != null && !normalizedSha.equals(actualSha)) {
                throw new IOException("Extension JAR SHA-256 mismatch: expected " + normalizedSha + ", got " + actualSha);
            }

            List<String> providers = validateSpiJar(resolvedJar);

            Files.createDirectories(jarsDirectory);
            SafePaths.requireNoUntrustedSymlinks(jarsDirectory, "Extension JAR directory contains a symbolic link");
            Path destination = jarsDirectory.resolve(fileName).normalize();
            if (!destination.startsWith(jarsDirectory)) {
                throw new IllegalArgumentException("Invalid extension JAR target path: " + fileName);
            }
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) && !replace) {
                throw new IllegalArgumentException(
                        "Extension JAR is already installed: " + fileName + " (use --replace to overwrite)");
            }

            Path staged = Files.createTempFile(jarsDirectory, ".stage-", ".jar");
            try {
                Files.copy(resolvedJar, staged, StandardCopyOption.REPLACE_EXISTING);
                try {
                    Files.move(staged, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(staged, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(staged);
            }

            return new InstalledJar(fileName, destination, providers, actualSha);
        } finally {
            if (tempRoot != null) {
                deleteQuietly(tempRoot);
            }
        }
    }

    /** List all drop-in JAR files currently present in {@code <extensionsRoot>/jars/}. */
    public List<Path> listJars() throws IOException {
        if (!Files.isDirectory(jarsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (var stream = Files.list(jarsDirectory)) {
            return stream
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
    }

    /**
     * Remove a drop-in extension JAR by exact filename (e.g. {@code my-ext-1.0.jar}),
     * filename without {@code .jar} ({@code my-ext-1.0}), exact provider class name,
     * or an explicit resolved path inside {@code <extensionsRoot>/jars/}.
     */
    public Optional<String> remove(String identifier, Path resolvedCodeSourceJar) throws IOException {
        if (identifier == null || identifier.isBlank()) {
            return Optional.empty();
        }
        if (!Files.isDirectory(jarsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        String target = identifier.trim();

        // 1. Exact filename or filename stem match (works even when drop-in JARs were bypassed on launch)
        for (Path jar : listJars()) {
            String name = jar.getFileName().toString();
            String stem = name.substring(0, name.length() - 4);
            if (name.equals(target) || stem.equals(target)) {
                Files.delete(jar);
                return Optional.of(name);
            }
        }

        // 2. Loaded CliExtension descriptor CodeSource match (allows `kompile extension remove <descriptor-id>`)
        if (resolvedCodeSourceJar != null) {
            Path normalized = resolvedCodeSourceJar.toAbsolutePath().normalize();
            if (normalized.startsWith(jarsDirectory)
                    && Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                String name = normalized.getFileName().toString();
                Files.delete(normalized);
                return Optional.of(name);
            }
        }

        // 3. Exact provider class name match inside META-INF/services/ai.kompile.cli.plugin.api.CliExtension
        List<Path> providerMatches = new ArrayList<>();
        for (Path jar : listJars()) {
            try {
                if (readProvidersIfPresent(jar).contains(target)) {
                    providerMatches.add(jar);
                }
            } catch (IOException ignored) {
                // Corrupt JAR can still be removed by filename above.
            }
        }
        if (providerMatches.size() == 1) {
            Path match = providerMatches.get(0);
            String name = match.getFileName().toString();
            Files.delete(match);
            return Optional.of(name);
        }

        return Optional.empty();
    }

    /** Statically verify that {@code jarPath} is a valid JAR declaring at least one existing {@code CliExtension}. */
    static List<String> validateSpiJar(Path jarPath) throws IOException {
        try (ZipFile zip = new ZipFile(jarPath.toFile(), StandardCharsets.UTF_8)) {
            int entryCount = 0;
            Set<String> entryNames = new LinkedHashSet<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                entryCount++;
                if (entryCount > MAX_JAR_ENTRIES) {
                    throw new IOException("Extension JAR exceeds maximum entry count (" + MAX_JAR_ENTRIES + ")");
                }
                entryNames.add(entry.getName());
            }

            ZipEntry serviceEntry = zip.getEntry(SERVICE_RESOURCE);
            if (serviceEntry == null || serviceEntry.isDirectory()) {
                throw new IllegalArgumentException(
                        "JAR does not declare " + SERVICE_RESOURCE
                                + " (not a Kompile SPI extension JAR). For non-SPI runnable JARs, package with extension.json (kind: \"jar\").");
            }

            List<String> providers = readProviders(zip, serviceEntry);
            if (providers.isEmpty()) {
                throw new IllegalArgumentException(
                        "Extension JAR service file " + SERVICE_RESOURCE + " declares no CliExtension provider classes");
            }
            for (String provider : providers) {
                String classEntry = provider.replace('.', '/') + ".class";
                if (!entryNames.contains(classEntry)) {
                    throw new IllegalArgumentException(
                            "Extension JAR declares provider " + provider
                                    + " in " + SERVICE_RESOURCE + " but is missing " + classEntry);
                }
            }
            return List.copyOf(providers);
        }
    }

    private static List<String> readProvidersIfPresent(Path jarPath) throws IOException {
        try (ZipFile zip = new ZipFile(jarPath.toFile(), StandardCharsets.UTF_8)) {
            ZipEntry entry = zip.getEntry(SERVICE_RESOURCE);
            if (entry == null || entry.isDirectory()) {
                return List.of();
            }
            return readProviders(zip, entry);
        }
    }

    private static List<String> readProviders(ZipFile zip, ZipEntry entry) throws IOException {
        Set<String> providers = new LinkedHashSet<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int comment = line.indexOf('#');
                if (comment >= 0) {
                    line = line.substring(0, comment);
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (!PROVIDER_CLASS.matcher(trimmed).matches()) {
                    throw new IllegalArgumentException("Invalid CliExtension provider class name: " + trimmed);
                }
                providers.add(trimmed);
            }
        }
        return List.copyOf(providers);
    }

    private static void validateJarFileName(String fileName) {
        if (fileName == null || !SAFE_JAR_NAME.matcher(fileName).matches()) {
            throw new IllegalArgumentException(
                    "Invalid extension JAR filename (expected [A-Za-z0-9][A-Za-z0-9._-]*.jar): " + fileName);
        }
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
                throw new IOException("Extension JAR download failed with HTTP " + response.statusCode() + ": " + uri);
            }
        }
        long total = 0;
        try (InputStream in = response.body(); OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[16_384];
            int read;
            while ((read = in.read(buf)) >= 0) {
                total += read;
                if (total > MAX_JAR_BYTES) {
                    throw new IOException("Downloaded extension JAR exceeds 512 MiB limit: " + uri);
                }
                out.write(buf, 0, read);
            }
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
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void deleteQuietly(Path dir) {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
