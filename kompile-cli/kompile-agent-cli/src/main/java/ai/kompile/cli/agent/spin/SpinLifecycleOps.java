/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.utils.HashUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Operational lifecycle helpers for installed Kompile spins:
 * verified upgrades, release qualification receipts, and redacted support bundles.
 */
public final class SpinLifecycleOps {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_LOG_BYTES_PER_FILE = 64 * 1024;
    private static final int MAX_LOG_FILES = 20;
    private static final List<Pattern> REDACTION_PATTERNS = List.of(
            Pattern.compile("(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----"),
            Pattern.compile("(?i)(authorization\\s*[:=]\\s*bearer\\s+)[^\\s\"']+"),
            Pattern.compile("(?i)((?:api[_-]?key|token|secret|password|passwd|private[_-]?key|access[_-]?key|credential)\\s*[:=]\\s*[\"']?)([^\\s\"',;}]+)"),
            Pattern.compile("\\b(?:sk-[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{20,}|gho_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,}|xox[baprs]-[A-Za-z0-9-]{10,})\\b")
    );

    private SpinLifecycleOps() { }

    /**
     * Upgrade (or install) a spin from a local archive path or a verified URL ({@code https://} or {@code file://}).
     * Remote URLs require either {@code trustedPublicKey} or {@code expectedSha256}.
     */
    public static UpgradeResult upgrade(String sourceOrUrl,
                                        Path requestedHome,
                                        Path signature,
                                        Path trustedPublicKey,
                                        String expectedSha256) throws IOException {
        if (sourceOrUrl == null || sourceOrUrl.isBlank()) {
            throw new IOException("Upgrade source path or URL is required");
        }
        String normalizedSha = normalizeOptionalSha(expectedSha256);
        String previousReleaseId = null;
        if (requestedHome != null) {
            try {
                previousReleaseId = SpinInstallation.current(requestedHome).releaseId();
            } catch (IOException ignored) {
                // Fresh install or uninitialized home.
            }
        }

        Path stagedDir = null;
        try {
            Path archivePath;
            Path resolvedSignature = signature;
            if (isUrl(sourceOrUrl)) {
                URI uri = URI.create(sourceOrUrl.trim());
                String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
                boolean localHttp = "http".equals(scheme)
                        && ("127.0.0.1".equals(uri.getHost()) || "localhost".equalsIgnoreCase(uri.getHost()));
                if (!"https".equals(scheme) && !"file".equals(scheme) && !localHttp) {
                    throw new IOException("Upgrade URL must use https:// or file:// (got " + scheme + ")");
                }
                if (!"file".equals(scheme) && trustedPublicKey == null && normalizedSha == null) {
                    throw new IOException("Remote spin upgrades require --trusted-key or --sha256");
                }
                stagedDir = SessionTmpPaths.createTempDirectory("kompile-spin-upgrade-");
                archivePath = stagedDir.resolve("upgrade.kspin");
                fetchUri(uri, archivePath);
                if (trustedPublicKey != null && resolvedSignature == null) {
                    URI sigUri = URI.create(sourceOrUrl.trim() + ".sig");
                    Path sigPath = stagedDir.resolve("upgrade.kspin.sig");
                    fetchUri(sigUri, sigPath);
                    resolvedSignature = sigPath;
                }
            } else {
                archivePath = Path.of(sourceOrUrl.trim()).toAbsolutePath().normalize();
            }

            if (normalizedSha != null) {
                String actualSha = HashUtils.sha256Hex(archivePath);
                if (!normalizedSha.equals(actualSha)) {
                    throw new IOException("Spin archive SHA-256 mismatch: expected "
                            + normalizedSha + ", actual " + actualSha);
                }
            }

            if (previousReleaseId == null && requestedHome == null) {
                try {
                    SpinArchive.Identity id = SpinArchive.readIdentity(archivePath);
                    previousReleaseId = SpinInstallation.current(SpinInstallation.defaultHome(id.id())).releaseId();
                } catch (IOException ignored) {
                    // Fresh default-home install.
                }
            }

            SpinInstallation.Installed installed = SpinInstallation.install(
                    archivePath, requestedHome, resolvedSignature, trustedPublicKey);
            return new UpgradeResult(previousReleaseId, installed);
        } finally {
            SpinArchive.deleteTree(stagedDir);
        }
    }

    /**
     * Run deterministic installation qualification checks on the active release and write an
     * immutable qualification receipt under {@code <home>/receipts/<releaseId>.qualification.json}
     * without modifying the signed release directory.
     */
    public static QualificationResult qualify(Path home) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        SpinInstallation.Current current = SpinInstallation.current(normalizedHome);
        SpinDefinition def = current.definition();
        List<CheckResult> checks = new ArrayList<>();

        // 1. Checksum integrity
        try {
            SpinArchive.verifyDirectory(current.release());
            checks.add(new CheckResult("release_checksums", true,
                    "All files in " + current.releaseId() + " match manifest.sha256"));
        } catch (IOException e) {
            checks.add(new CheckResult("release_checksums", false, e.getMessage()));
        }

        // 2. Launcher present
        Path launcher = normalizedHome.resolve("bin").resolve(def.commandName());
        boolean hasLauncher = Files.isRegularFile(launcher, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(launcher);
        checks.add(new CheckResult("launcher", hasLauncher,
                hasLauncher ? launcher.toString() : "Missing launcher: " + launcher));

        // 3. Workspace metadata present
        Path spinJson = current.workspace().resolve(".kompile").resolve("spin.json");
        boolean hasWorkspaceMeta = Files.isRegularFile(spinJson, LinkOption.NOFOLLOW_LINKS);
        checks.add(new CheckResult("workspace_metadata", hasWorkspaceMeta,
                hasWorkspaceMeta ? spinJson.toString() : "Missing workspace metadata: " + spinJson));

        // 4. Embedded runtime check (if embedded)
        if ("embedded".equals(def.delivery())) {
            Path runtime = current.release().resolve("runtime");
            boolean ok = SpinDefinition.hasRuntimeDistribution(runtime, def.requiresLocalModelRuntime());
            checks.add(new CheckResult("embedded_runtime", ok,
                    ok ? "Embedded runtime verified under " + runtime
                            : "Embedded runtime incomplete under " + runtime));
        }

        // 5. Bundled models exist
        boolean modelsOk = true;
        List<String> missingModels = new ArrayList<>();
        for (SpinDefinition.ModelAsset model : def.models()) {
            if (!Files.isRegularFile(model.path(), LinkOption.NOFOLLOW_LINKS)) {
                modelsOk = false;
                missingModels.add(model.id());
            }
        }
        checks.add(new CheckResult("bundled_models", modelsOk,
                modelsOk ? def.models().size() + " bundled model(s) verified"
                        : "Missing models: " + String.join(", ", missingModels)));

        // 6. Bundled MCP servers exist
        boolean mcpOk = true;
        List<String> missingMcp = new ArrayList<>();
        for (SpinDefinition.McpServerAsset server : def.mcpServers()) {
            if (server.bundled() && (server.commandPath() == null
                    || !Files.isRegularFile(server.commandPath(), LinkOption.NOFOLLOW_LINKS))) {
                mcpOk = false;
                missingMcp.add(server.id());
            }
        }
        checks.add(new CheckResult("bundled_mcp_servers", mcpOk,
                mcpOk ? def.mcpServers().size() + " MCP server(s) checked"
                        : "Missing bundled MCP command(s): " + String.join(", ", missingMcp)));

        // 7. Lock & SBOM presence
        boolean hasLock = Files.isRegularFile(current.release().resolve(SpinDefinition.LOCK_FILE),
                LinkOption.NOFOLLOW_LINKS);
        boolean hasSbom = Files.isRegularFile(current.release().resolve(SpinDefinition.SBOM_FILE),
                LinkOption.NOFOLLOW_LINKS);
        checks.add(new CheckResult("release_sbom_and_lock", hasLock,
                "spin-lock.json=" + hasLock + ", spin-sbom.cdx.json=" + hasSbom));

        boolean passed = checks.stream().allMatch(CheckResult::passed);
        String manifestSha = HashUtils.sha256Hex(current.release().resolve(SpinDefinition.CHECKSUM_MANIFEST));

        ObjectNode receipt = JSON.createObjectNode();
        receipt.put("schemaVersion", 1);
        receipt.put("spinId", def.id());
        receipt.put("displayName", def.displayName());
        receipt.put("version", def.version());
        receipt.put("releaseId", current.releaseId());
        receipt.put("status", passed ? "PASSED" : "FAILED");
        receipt.put("qualifiedAt", Instant.now().toString());
        receipt.put("hostOs", System.getProperty("os.name", "unknown"));
        receipt.put("hostArch", System.getProperty("os.arch", "unknown"));
        receipt.put("releaseManifestSha256", manifestSha);
        ArrayNode checksNode = receipt.putArray("checks");
        for (CheckResult check : checks) {
            checksNode.addObject()
                    .put("name", check.name())
                    .put("passed", check.passed())
                    .put("detail", check.detail());
        }
        String canonicalPayload = JSON.writeValueAsString(receipt);
        receipt.put("receiptSha256", HashUtils.sha256Hex(canonicalPayload.getBytes(StandardCharsets.UTF_8)));

        Path receiptsDir = normalizedHome.resolve("receipts");
        Files.createDirectories(receiptsDir);
        Path receiptPath = receiptsDir.resolve(current.releaseId() + ".qualification.json");
        Files.writeString(receiptPath,
                JSON.writerWithDefaultPrettyPrinter().writeValueAsString(receipt) + "\n",
                StandardCharsets.UTF_8);

        return new QualificationResult(passed, current.releaseId(), receiptPath, checks);
    }

    /**
     * Collect a redacted diagnostic support bundle (.zip) for an installed spin.
     * Never copies raw secrets, private keys, or model weights.
     */
    public static SupportBundleResult supportBundle(Path home, Path outputZip) throws IOException {
        if (home == null) throw new IOException("Spin home is required");
        Path normalizedHome = home.toAbsolutePath().normalize();
        SpinInstallation.Current current = SpinInstallation.current(normalizedHome);
        Path target = outputZip == null
                ? normalizedHome.resolve("support-" + current.definition().id()
                        + "-" + current.releaseId() + ".zip")
                : outputZip.toAbsolutePath().normalize();
        if (target.getParent() != null) Files.createDirectories(target.getParent());

        List<String> included = new ArrayList<>();
        Path temp = target.resolveSibling("." + target.getFileName() + ".tmp-" + UUID.randomUUID());
        try (ZipOutputStream zip = new ZipOutputStream(
                new BufferedOutputStream(Files.newOutputStream(temp)))) {
            // 1. Redacted summary
            StringBuilder summary = new StringBuilder();
            summary.append("Spin ID: ").append(current.definition().id()).append('\n');
            summary.append("Display Name: ").append(current.definition().displayName()).append('\n');
            summary.append("Version: ").append(current.definition().version()).append('\n');
            summary.append("Active Release: ").append(current.releaseId()).append('\n');
            summary.append("Delivery: ").append(current.definition().delivery()).append('\n');
            summary.append("Host OS: ").append(System.getProperty("os.name", "unknown")).append('\n');
            summary.append("Host Arch: ").append(System.getProperty("os.arch", "unknown")).append('\n');
            summary.append("Generated At: ").append(Instant.now()).append('\n');
            summary.append("\nReleases:\n");
            for (SpinInstallation.ReleaseInfo rel : SpinInstallation.listReleases(normalizedHome)) {
                summary.append("  - ").append(rel.releaseId())
                        .append(" (version=").append(rel.version())
                        .append(rel.active() ? ", active" : "")
                        .append(rel.previous() ? ", previous" : "")
                        .append(rel.valid() ? ", valid" : ", invalid: " + rel.error())
                        .append(")\n");
            }
            addRedactedTextEntry(zip, "summary.txt", summary.toString(), included);

            // 2. Release lock & SBOM
            copyRedactedFileIfPresent(zip, current.release().resolve(SpinDefinition.LOCK_FILE),
                    "release/spin-lock.json", included);
            copyRedactedFileIfPresent(zip, current.release().resolve(SpinDefinition.SBOM_FILE),
                    "release/spin-sbom.cdx.json", included);
            copyRedactedFileIfPresent(zip, current.release().resolve(SpinDefinition.MANIFEST),
                    "release/spin.yaml", included);

            // 3. Workspace spin.json
            copyRedactedFileIfPresent(zip, current.workspace().resolve(".kompile").resolve("spin.json"),
                    "workspace/spin.json", included);

            // 4. Receipts (qualification & provisioning)
            Path receiptsDir = normalizedHome.resolve("receipts");
            if (Files.isDirectory(receiptsDir, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.list(receiptsDir)) {
                    for (Path f : files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                            .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList()) {
                        copyRedactedFileIfPresent(zip, f, "receipts/" + f.getFileName(), included);
                    }
                }
            }
            Path assetReceipt = normalizedHome.resolve("installation-assets")
                    .resolve(current.releaseId()).resolve("install-receipt.json");
            copyRedactedFileIfPresent(zip, assetReceipt,
                    "receipts/install-receipt.json", included);

            // 5. Recent redacted logs (bounded tail)
            int logCount = 0;
            for (Path logDir : List.of(
                    normalizedHome.resolve("logs"),
                    current.workspace().resolve(".kompile").resolve("logs"))) {
                if (!Files.isDirectory(logDir, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var stream = Files.walk(logDir, 2)) {
                    List<Path> logFiles = stream
                            .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                            .filter(p -> !Files.isSymbolicLink(p))
                            .filter(p -> {
                                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                return n.endsWith(".log") || n.endsWith(".txt") || n.endsWith(".out");
                            })
                            .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                            .toList();
                    for (Path log : logFiles) {
                        if (logCount >= MAX_LOG_FILES) break;
                        String tail = readTailUtf8(log, MAX_LOG_BYTES_PER_FILE);
                        String entryName = "logs/" + logDir.relativize(log).toString().replace('\\', '/');
                        if (!included.contains(entryName)) {
                            addRedactedTextEntry(zip, entryName, tail, included);
                            logCount++;
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(temp);
            throw failure;
        }
        SpinArchive.moveAtomic(temp, target);
        return new SupportBundleResult(target, Files.size(target), included);
    }

    /** Redact secrets, tokens, passwords, and private keys from diagnostic text. */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) return "";
        String sanitized = text;
        sanitized = REDACTION_PATTERNS.get(0).matcher(sanitized).replaceAll("[REDACTED-PRIVATE-KEY]");
        sanitized = REDACTION_PATTERNS.get(1).matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = REDACTION_PATTERNS.get(2).matcher(sanitized).replaceAll("$1[REDACTED]");
        sanitized = REDACTION_PATTERNS.get(3).matcher(sanitized).replaceAll("[REDACTED-TOKEN]");
        return sanitized;
    }

    private static void copyRedactedFileIfPresent(ZipOutputStream zip, Path source,
                                                  String entryName, List<String> included) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) {
            return;
        }
        String text = readTailUtf8(source, 512 * 1024);
        addRedactedTextEntry(zip, entryName, text, included);
    }

    private static void addRedactedTextEntry(ZipOutputStream zip, String entryName,
                                             String content, List<String> included) throws IOException {
        ZipEntry entry = new ZipEntry(entryName);
        zip.putNextEntry(entry);
        zip.write(redact(content).getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
        included.add(entryName);
    }

    private static String readTailUtf8(Path file, int maxBytes) throws IOException {
        long size = Files.size(file);
        if (size <= maxBytes) {
            return Files.readString(file, StandardCharsets.UTF_8);
        }
        byte[] buf = new byte[maxBytes];
        try (var channel = Files.newByteChannel(file)) {
            channel.position(size - maxBytes);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf);
            while (bb.hasRemaining()) {
                if (channel.read(bb) < 0) break;
            }
        }
        return "... [truncated to last " + maxBytes + " bytes]\n" + new String(buf, StandardCharsets.UTF_8);
    }

    private static boolean isUrl(String value) {
        String lower = value.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("file://");
    }

    private static String normalizeOptionalSha(String value) throws IOException {
        if (value == null || value.isBlank()) return null;
        String clean = value.trim().toLowerCase(Locale.ROOT);
        if (!clean.matches("[0-9a-f]{64}")) {
            throw new IOException("Expected 64-character hex SHA-256, got: " + value);
        }
        return clean;
    }

    static void fetchUri(URI uri, Path destination) throws IOException {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            Path src = Path.of(uri).toAbsolutePath().normalize();
            if (!Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Source file does not exist: " + src);
            }
            Files.copy(src, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        HttpClient client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(30))
                .build();
        HttpRequest request = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(Duration.ofMinutes(10))
                .header("User-Agent", "kompile-spin")
                .build();
        try {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("HTTP " + response.statusCode() + " fetching " + uri);
            }
            try (InputStream in = response.body();
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(destination))) {
                in.transferTo(out);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted fetching " + uri, e);
        }
    }

    public record UpgradeResult(String previousReleaseId, SpinInstallation.Installed installed) { }

    public record CheckResult(String name, boolean passed, String detail) { }

    public record QualificationResult(boolean passed, String releaseId, Path receiptPath,
                                      List<CheckResult> checks) { }

    public record SupportBundleResult(Path archivePath, long bytes, List<String> entries) { }
}
