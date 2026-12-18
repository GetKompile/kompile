/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.modelmanager;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/** Direct, atomic, checksum-verifying component acquisition for managed model manifests. */
public final class ManagedModelArtifactDownloader {
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final int VERIFY_BUFFER_SIZE = 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 30_000;
    private static final int READ_TIMEOUT_MS = 120_000;
    private static final int MAX_REDIRECTS = 8;
    private static final long MAX_UNDECLARED_COMPONENT_BYTES = 2L * 1024L * 1024L * 1024L;

    public record Acquisition(
            ManagedModelArtifactCatalog.Definition definition,
            Path directory,
            Map<String, Path> components,
            boolean downloaded) {
        public Acquisition {
            components = Map.copyOf(components);
        }

        public Path primaryModel() {
            return components.get(definition.primaryComponentKey());
        }

        public Path tokenizer() {
            return components.get(definition.tokenizerComponentKey());
        }
    }

    public Acquisition acquire(
            ManagedModelArtifactCatalog.Definition definition,
            Path targetDirectory,
            boolean force,
            boolean dryRun) throws IOException {
        return acquire(definition, targetDirectory, force, dryRun, defaultHuggingFaceToken());
    }

    public Acquisition acquire(
            ManagedModelArtifactCatalog.Definition definition,
            Path targetDirectory,
            boolean force,
            boolean dryRun,
            String bearerToken) throws IOException {
        Path directory = targetDirectory.toAbsolutePath().normalize();
        Map<String, Path> components = new LinkedHashMap<>();
        boolean downloaded = false;
        if (!dryRun) {
            Files.createDirectories(directory);
        }

        for (ManagedModelArtifactCatalog.Component component : definition.components()) {
            Path target = directory.resolve(component.localFileName()).normalize();
            if (!target.startsWith(directory)) {
                throw new IOException("Managed model component escapes target directory: "
                        + component.localFileName());
            }
            components.put(component.key(), target);
            if (dryRun) {
                continue;
            }
            if (!force && validCached(target, component.sha256(), component.expectedBytes())) {
                continue;
            }
            URL url = componentUrl(definition, component);
            download(url, target, component.sha256(), component.expectedBytes(), bearerToken, 0);
            downloaded = true;
        }
        return new Acquisition(definition, directory, components, downloaded);
    }

    public static URL componentUrl(
            ManagedModelArtifactCatalog.Definition definition,
            ManagedModelArtifactCatalog.Component component) throws IOException {
        if (!"HUGGINGFACE".equalsIgnoreCase(definition.source())) {
            throw new IOException("Unsupported managed model source: " + definition.source());
        }
        return URI.create("https://huggingface.co/" + definition.repository()
                + "/resolve/" + definition.revision() + "/" + component.remotePath()).toURL();
    }

    private void download(
            URL url, Path target, String expectedSha256, long expectedBytes, String bearerToken, int redirects)
            throws IOException {
        if (redirects > MAX_REDIRECTS) {
            throw new IOException("Too many redirects downloading " + url);
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("User-Agent", "Kompile-ModelManager/1.0");
        if (bearerToken != null && !bearerToken.isBlank() && isHuggingFaceAuthHost(url)) {
            connection.setRequestProperty("Authorization", "Bearer " + bearerToken.trim());
        }
        int status = connection.getResponseCode();
        if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
            String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (location == null || location.isBlank()) {
                throw new IOException("Redirect without Location downloading " + url);
            }
            download(resolveRedirect(url, location), target, expectedSha256, expectedBytes,
                    bearerToken, redirects + 1);
            return;
        }
        if (status != HttpURLConnection.HTTP_OK) {
            connection.disconnect();
            throw new IOException("HTTP " + status + " downloading " + url);
        }

        long contentLength = connection.getContentLengthLong();
        if (expectedBytes > 0 && contentLength >= 0 && contentLength != expectedBytes) {
            connection.disconnect();
            throw new IOException("Content-Length mismatch downloading " + url
                    + ": expected " + expectedBytes + " bytes but server declared "
                    + contentLength);
        }
        long byteLimit = expectedBytes > 0 ? expectedBytes : MAX_UNDECLARED_COMPONENT_BYTES;
        if (contentLength > byteLimit) {
            connection.disconnect();
            throw new IOException("Managed model component exceeds download limit: " + contentLength
                    + " > " + byteLimit + " bytes");
        }

        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Path temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".part");
        try {
            MessageDigest inlineDigest = (expectedSha256 != null && !expectedSha256.isBlank())
                    ? newSha256Digest() : null;
            long written;
            try (InputStream input = new BufferedInputStream(connection.getInputStream(), BUFFER_SIZE);
                 OutputStream output = new BufferedOutputStream(Files.newOutputStream(temp), BUFFER_SIZE)) {
                written = copyBounded(input, output, byteLimit, inlineDigest);
            }
            if (expectedBytes > 0 && written != expectedBytes) {
                throw new IOException("Size mismatch for " + temp.getFileName()
                        + ": expected " + expectedBytes + " bytes but got " + written);
            }
            if (inlineDigest != null) {
                String actual = HexFormat.of().formatHex(inlineDigest.digest());
                if (!expectedSha256.equalsIgnoreCase(actual)) {
                    throw new IOException("SHA-256 mismatch for " + temp.getFileName()
                            + ": expected " + expectedSha256 + " but got " + actual);
                }
            } else if (written == 0L) {
                throw new IOException("Downloaded model component is empty: " + temp);
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            connection.disconnect();
            Files.deleteIfExists(temp);
        }
    }

    static long copyBounded(InputStream input, OutputStream output, long maxBytes)
            throws IOException {
        return copyBounded(input, output, maxBytes, null);
    }

    private static long copyBounded(
            InputStream input, OutputStream output, long maxBytes, MessageDigest digest)
            throws IOException {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        byte[] buffer = new byte[BUFFER_SIZE];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            if (total > maxBytes - read) {
                throw new IOException("Managed model download exceeded " + maxBytes + " bytes");
            }
            output.write(buffer, 0, read);
            if (digest != null) {
                digest.update(buffer, 0, read);
            }
            total += read;
        }
        return total;
    }

    static URL resolveRedirect(URL current, String location) throws IOException {
        URL resolved = URI.create(current.toString()).resolve(location).toURL();
        if (!"https".equalsIgnoreCase(resolved.getProtocol())) {
            throw new IOException("Refusing non-HTTPS managed model redirect from "
                    + current + " to " + resolved);
        }
        String host = resolved.getHost() == null ? "" : resolved.getHost().toLowerCase();
        if (!(host.equals("huggingface.co") || host.endsWith(".huggingface.co")
                || host.equals("hf.co") || host.endsWith(".hf.co")
                || host.equals("xethub.hf.co") || host.endsWith(".xethub.hf.co"))) {
            throw new IOException("Refusing managed model redirect to untrusted host: " + resolved);
        }
        return resolved;
    }

    static boolean isHuggingFaceAuthHost(URL url) {
        String host = url == null || url.getHost() == null ? "" : url.getHost().toLowerCase();
        return host.equals("huggingface.co") || host.equals("hf.co");
    }

    private static String defaultHuggingFaceToken() {
        String token = System.getenv("HF_TOKEN");
        if (token != null && !token.isBlank()) {
            return token.trim();
        }
        token = System.getenv("HUGGING_FACE_HUB_TOKEN");
        return token != null && !token.isBlank() ? token.trim() : null;
    }

    private static boolean validCached(
            Path target, String expectedSha256, long expectedBytes) throws IOException {
        if (!Files.isRegularFile(target)) {
            return false;
        }
        if (expectedBytes > 0 && Files.size(target) != expectedBytes) {
            return false;
        }
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            return Files.size(target) > 0;
        }
        return expectedSha256.equalsIgnoreCase(sha256(target));
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest digest = newSha256Digest();
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[VERIFY_BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
