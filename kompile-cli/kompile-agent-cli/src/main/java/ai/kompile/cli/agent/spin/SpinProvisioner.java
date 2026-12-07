/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import ai.kompile.utils.HashUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Downloads and SHA-256-verifies pinned optional/large installation assets declared in a
 * {@code provision-manifest.json} into {@code <home>/installation-assets/<releaseId>/},
 * writing an {@code install-receipt.json} without modifying the immutable signed release.
 */
public final class SpinProvisioner {
    public static final String DEFAULT_MANIFEST = "provision-manifest.json";
    private static final ObjectMapper JSON = new ObjectMapper();

    private SpinProvisioner() { }

    public static ProvisionResult provision(Path home, Path explicitManifest) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        SpinInstallation.Current current = SpinInstallation.current(normalizedHome);

        Path manifestPath = resolveManifest(current.release(), explicitManifest);
        JsonNode root = JSON.readTree(manifestPath.toFile());
        if (root == null || !root.isObject() || !root.path("assets").isArray()) {
            throw new IOException("provision-manifest.json must contain an 'assets' array: " + manifestPath);
        }

        String hostOs = normalizedHostOs();
        String hostArch = normalizedHostArch();
        Path assetsRoot = normalizedHome.resolve("installation-assets")
                .resolve(current.releaseId()).normalize();
        if (!assetsRoot.startsWith(normalizedHome)) {
            throw new IOException("Provision destination escapes spin home");
        }
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(assetsRoot,
                "installation-assets path contains a symbolic link");
        Files.createDirectories(assetsRoot);

        List<ProvisionedAsset> results = new ArrayList<>();
        for (JsonNode entry : root.path("assets")) {
            if (!entry.isObject()) {
                throw new IOException("Each asset entry in provision-manifest.json must be an object");
            }
            String id = requireText(entry, "id");
            String urlStr = requireText(entry, "url");
            String expectedSha = requireText(entry, "sha256").toLowerCase(Locale.ROOT);
            if (!expectedSha.matches("[0-9a-f]{64}")) {
                throw new IOException("Provision asset '" + id + "' has invalid sha256: " + expectedSha);
            }
            String targetRel = requireRelativePath(entry.path("targetPath").asText(""));
            String osFilter = entry.path("os").asText("").trim().toLowerCase(Locale.ROOT);
            String archFilter = entry.path("architecture").asText("").trim().toLowerCase(Locale.ROOT);
            if (!osFilter.isEmpty() && !osFilter.equals(hostOs)) {
                results.add(new ProvisionedAsset(id, targetRel, expectedSha, 0L, "skipped-os"));
                continue;
            }
            if (!archFilter.isEmpty() && !archFilter.equals(hostArch)) {
                results.add(new ProvisionedAsset(id, targetRel, expectedSha, 0L, "skipped-arch"));
                continue;
            }

            URI uri = URI.create(urlStr);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean localHttp = "http".equals(scheme)
                    && ("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost()));
            if (!"https".equals(scheme) && !"file".equals(scheme) && !localHttp) {
                throw new IOException("Provision asset '" + id + "' URL must use https:// or file://");
            }

            Path dest = assetsRoot.resolve(targetRel).normalize();
            if (!dest.startsWith(assetsRoot)) {
                throw new IOException("Provision targetPath escapes installation-assets: " + targetRel);
            }
            if (Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(dest)) {
                String existingSha = HashUtils.sha256Hex(dest);
                if (expectedSha.equals(existingSha)) {
                    results.add(new ProvisionedAsset(id, targetRel, expectedSha,
                            Files.size(dest), "cached"));
                    continue;
                }
            }

            Files.createDirectories(dest.getParent());
            Path temp = dest.resolveSibling("." + dest.getFileName() + ".tmp-" + UUID.randomUUID());
            try {
                SpinLifecycleOps.fetchUri(uri, temp);
                String actualSha = HashUtils.sha256Hex(temp);
                if (!expectedSha.equals(actualSha)) {
                    throw new IOException("Provision asset '" + id + "' SHA-256 mismatch: expected "
                            + expectedSha + ", actual " + actualSha);
                }
                SpinArchive.moveAtomic(temp, dest);
                results.add(new ProvisionedAsset(id, targetRel, actualSha,
                        Files.size(dest), "downloaded"));
            } finally {
                Files.deleteIfExists(temp);
            }
        }

        ObjectNode receipt = JSON.createObjectNode();
        receipt.put("schemaVersion", 1);
        receipt.put("spinId", current.definition().id());
        receipt.put("version", current.definition().version());
        receipt.put("releaseId", current.releaseId());
        receipt.put("provisionedAt", Instant.now().toString());
        receipt.put("hostOs", hostOs);
        receipt.put("hostArch", hostArch);
        receipt.put("manifestSha256", HashUtils.sha256Hex(manifestPath));
        ArrayNode assetsNode = receipt.putArray("assets");
        for (ProvisionedAsset asset : results) {
            assetsNode.addObject()
                    .put("id", asset.id())
                    .put("targetPath", asset.targetPath())
                    .put("sha256", asset.sha256())
                    .put("bytes", asset.bytes())
                    .put("status", asset.status());
        }
        Path receiptPath = assetsRoot.resolve("install-receipt.json");
        Files.writeString(receiptPath,
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(receipt) + "\n",
                StandardCharsets.UTF_8);

        return new ProvisionResult(current.releaseId(), assetsRoot, receiptPath, results);
    }

    private static Path resolveManifest(Path releaseDir, Path explicitManifest) throws IOException {
        if (explicitManifest != null) {
            Path p = explicitManifest.toAbsolutePath().normalize();
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)) {
                throw new IOException("Provision manifest is not a regular file: " + p);
            }
            return p;
        }
        Path rootManifest = releaseDir.resolve(DEFAULT_MANIFEST);
        if (Files.isRegularFile(rootManifest, LinkOption.NOFOLLOW_LINKS)) return rootManifest;
        Path projectManifest = releaseDir.resolve("project").resolve(DEFAULT_MANIFEST);
        if (Files.isRegularFile(projectManifest, LinkOption.NOFOLLOW_LINKS)) return projectManifest;
        throw new IOException("No " + DEFAULT_MANIFEST + " found in release " + releaseDir
                + " (pass --manifest <path>)");
    }

    private static String requireText(JsonNode node, String field) throws IOException {
        String val = node.path(field).asText("").trim();
        if (val.isEmpty()) throw new IOException("Missing required provision field: " + field);
        return val;
    }

    private static String requireRelativePath(String value) throws IOException {
        if (value == null || value.isBlank()) {
            throw new IOException("Missing required provision field: targetPath");
        }
        String norm = value.trim().replace('\\', '/');
        while (norm.startsWith("./")) norm = norm.substring(2);
        if (norm.startsWith("/") || norm.contains("..") || norm.contains(":")) {
            throw new IOException("Invalid provision targetPath: " + value);
        }
        return norm;
    }

    private static String normalizedHostOs() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) return "macosx";
        if (os.contains("win")) return "windows";
        return "linux";
    }

    private static String normalizedHostArch() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if ("amd64".equals(arch) || "x86_64".equals(arch)) return "x86_64";
        if ("aarch64".equals(arch) || "arm64".equals(arch)) return "arm64";
        return arch;
    }

    public record ProvisionedAsset(String id, String targetPath, String sha256,
                                   long bytes, String status) { }

    public record ProvisionResult(String releaseId, Path assetsRoot, Path receiptPath,
                                  List<ProvisionedAsset> assets) { }
}
