/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Configures Chromium-family browsers (Chrome, Chromium, Edge, Brave) to treat specific LAN or
 * Tailscale plain-HTTP Kompile origins as full Secure Contexts (unlocking WebGPU {@code navigator.gpu},
 * OPFS, and clipboard without HTTPS certificates or Root CA installation) via the official
 * {@code OverrideSecurityRestrictionsOnInsecureOrigin} browser policy.
 *
 * <p>Firefox and Safari do not provide an insecure-origin override; for those browsers use
 * {@code kompile web connect <peer>} (loopback {@code http://*.localhost}) or Let's Encrypt
 * DNS-01 ({@code kompile web --acme-domain <domain>}).</p>
 */
public final class BrowserOriginPolicyManager {

    public static final String POLICY_KEY = "OverrideSecurityRestrictionsOnInsecureOrigin";
    public static final String POLICY_FILENAME = "kompile-local-origins.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final List<Path> LINUX_POLICY_DIRS = List.of(
            Path.of("/etc/opt/chrome/policies/managed"),
            Path.of("/etc/chromium/policies/managed"),
            Path.of("/etc/opt/edge/policies/managed"),
            Path.of("/etc/brave/policies/managed"));

    private BrowserOriginPolicyManager() {
    }

    public record PolicyResult(
            boolean appliedLocally,
            List<String> origins,
            String policyJson,
            List<Path> writtenPaths,
            String summary,
            Map<String, String> manualCommands) {
    }

    /**
     * Collect normalized {@code http://<host>:<port>} origins from explicit user entries,
     * active local LAN/Tailscale addresses, and registered Kompile peers in {@code ~/.kompile/peer/}.
     */
    public static List<String> collectOrigins(
            Path homeDir,
            List<String> explicitOrigins,
            int defaultPort,
            boolean includeLocalAndPeers) {
        int port = defaultPort > 0 && defaultPort <= 65_535 ? defaultPort : 8081;
        LinkedHashSet<String> origins = new LinkedHashSet<>();

        if (explicitOrigins != null) {
            for (String raw : explicitOrigins) {
                String normalized = normalizeOrigin(raw, port);
                if (normalized != null) {
                    origins.add(normalized);
                }
            }
        }

        if (includeLocalAndPeers && homeDir != null) {
            for (String host : WebTlsKeystoreManager.collectLocalNetworkHosts()) {
                if (host == null || host.isBlank() || isLoopback(host)) {
                    continue;
                }
                String normalized = normalizeOrigin(host, port);
                if (normalized != null) {
                    origins.add(normalized);
                }
            }
            for (String peerHost : readRegisteredPeerHosts(homeDir)) {
                if (peerHost == null || peerHost.isBlank() || isLoopback(peerHost)) {
                    continue;
                }
                String normalized = normalizeOrigin(peerHost, port);
                if (normalized != null) {
                    origins.add(normalized);
                }
            }
        }

        return List.copyOf(origins);
    }

    /**
     * Normalize a raw origin, URL, {@code host:port}, or bare host/IP into {@code http://host:port}.
     */
    public static String normalizeOrigin(String raw, int defaultPort) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.startsWith("https://")) {
            return null;
        }
        String withScheme = trimmed.contains("://") ? trimmed : "http://" + trimmed;
        try {
            URI uri = URI.create(withScheme);
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                // Handle bare IPv6 literal without brackets
                if (trimmed.contains(":") && !trimmed.contains("/") && !trimmed.startsWith("[")) {
                    host = "[" + trimmed + "]";
                    return "http://" + host + ":" + defaultPort;
                }
                return null;
            }
            int port = uri.getPort() > 0 ? uri.getPort() : defaultPort;
            String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            return port == 80 ? ("http://" + formattedHost) : ("http://" + formattedHost + ":" + port);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Build the Chromium managed policy JSON document, optionally merging with an existing JSON file. */
    public static String buildPolicyJson(List<String> origins, String existingJson) {
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        if (existingJson != null && !existingJson.isBlank()) {
            try {
                JsonNode root = MAPPER.readTree(existingJson);
                JsonNode arr = root.path(POLICY_KEY);
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        String val = n.asText("").trim();
                        if (!val.isEmpty()) {
                            merged.add(val);
                        }
                    }
                }
            } catch (IOException ignored) {
                // Replace malformed existing file cleanly.
            }
        }
        if (origins != null) {
            for (String o : origins) {
                if (o != null && !o.isBlank()) {
                    merged.add(o.trim());
                }
            }
        }
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode arr = root.putArray(POLICY_KEY);
        for (String o : merged) {
            arr.add(o);
        }
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
        } catch (IOException e) {
            throw new IllegalStateException("Failed to serialize browser policy JSON", e);
        }
    }

    /**
     * Build manual copy-paste commands for Linux, macOS, Windows, and Chrome flags.
     */
    public static Map<String, String> buildManualCommands(List<String> origins) {
        Map<String, String> cmds = new LinkedHashMap<>();
        String joined = String.join(",", origins);
        String policyJson = buildPolicyJson(origins, null).replace("\n", " ").replace("'", "'\"'\"'");

        cmds.put("Chrome Flags (any OS)",
                "Open chrome://flags/#unsafely-treat-insecure-origin-as-secure -> Enable -> enter: " + joined + " -> Relaunch");
        cmds.put("Linux (Chrome)",
                "sudo mkdir -p /etc/opt/chrome/policies/managed && printf '%s\\n' '" + policyJson
                        + "' | sudo tee /etc/opt/chrome/policies/managed/" + POLICY_FILENAME + " >/dev/null");
        cmds.put("Linux (Flatpak Chrome)",
                "flatpak override --user --filesystem=/etc/opt/chrome/policies:ro com.google.Chrome");
        StringBuilder macArgs = new StringBuilder();
        for (String o : origins) {
            macArgs.append(" '").append(o).append("'");
        }
        cmds.put("macOS (Chrome)",
                "defaults write com.google.Chrome " + POLICY_KEY + " -array" + macArgs);
        StringBuilder winPs = new StringBuilder("$k='HKLM:\\SOFTWARE\\Policies\\Google\\Chrome\\")
                .append(POLICY_KEY).append("'; New-Item -Path $k -Force | Out-Null;");
        for (int i = 0; i < origins.size(); i++) {
            winPs.append(" Set-ItemProperty -Path $k -Name '").append(i + 1)
                    .append("' -Value '").append(origins.get(i)).append("';");
        }
        cmds.put("Windows (Admin PowerShell)", winPs.toString());
        return Collections.unmodifiableMap(cmds);
    }

    /**
     * Install the Chromium managed policy on the local machine (unless {@code printOnly} is true).
     */
    public static PolicyResult installPolicy(
            Path homeDir,
            List<String> origins,
            boolean printOnly,
            boolean useGuiElevation) throws IOException {
        Objects.requireNonNull(homeDir, "homeDir");
        List<String> cleanOrigins = origins == null ? List.of() : List.copyOf(new LinkedHashSet<>(origins));
        if (cleanOrigins.isEmpty()) {
            throw new IOException("No LAN/Tailscale HTTP origins found to trust. Pass explicit origins, e.g. http://192.168.1.194:8081");
        }
        Map<String, String> manual = buildManualCommands(cleanOrigins);
        String policyJson = buildPolicyJson(cleanOrigins, null);
        if (printOnly) {
            return new PolicyResult(
                    false,
                    cleanOrigins,
                    policyJson,
                    List.of(),
                    "Dry-run: generated Chromium insecure-origin policy for " + cleanOrigins.size() + " origin(s).",
                    manual);
        }

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            return installMacPolicy(cleanOrigins, policyJson, manual);
        }
        if (os.contains("win")) {
            return installWindowsPolicy(cleanOrigins, policyJson, manual);
        }
        return installLinuxPolicy(cleanOrigins, policyJson, manual, useGuiElevation);
    }

    private static PolicyResult installLinuxPolicy(
            List<String> origins,
            String defaultPolicyJson,
            Map<String, String> manual,
            boolean useGuiElevation) throws IOException {
        List<Path> targetDirs = new ArrayList<>();
        targetDirs.add(Path.of("/etc/opt/chrome/policies/managed"));
        for (Path dir : LINUX_POLICY_DIRS) {
            if (!targetDirs.contains(dir) && (Files.isDirectory(dir.getParent()) || Files.isDirectory(dir))) {
                targetDirs.add(dir);
            }
        }

        Path primaryFile = targetDirs.get(0).resolve(POLICY_FILENAME);
        String existing = Files.isRegularFile(primaryFile) ? Files.readString(primaryFile, StandardCharsets.UTF_8) : null;
        String mergedJson = buildPolicyJson(origins, existing);

        // Try direct write first (works when running as root).
        List<Path> written = new ArrayList<>();
        boolean directOk = true;
        for (Path dir : targetDirs) {
            try {
                Files.createDirectories(dir);
                Path file = dir.resolve(POLICY_FILENAME);
                Files.writeString(file, mergedJson, StandardCharsets.UTF_8);
                written.add(file);
            } catch (IOException | SecurityException e) {
                directOk = false;
                break;
            }
        }

        if (directOk && !written.isEmpty()) {
            grantFlatpakChromePolicyAccess();
            return new PolicyResult(
                    true,
                    origins,
                    mergedJson,
                    List.copyOf(written),
                    "Installed Chrome/Chromium Secure Context policy for " + origins.size()
                            + " origin(s). Restart Chrome to apply.",
                    manual);
        }

        // Write to temp file and elevate via pkexec (if --gui) or non-interactive sudo.
        Path tmp = Files.createTempFile("kompile-chrome-policy-", ".json");
        try {
            Files.writeString(tmp, mergedJson, StandardCharsets.UTF_8);
            StringBuilder sh = new StringBuilder();
            for (Path dir : targetDirs) {
                sh.append("mkdir -p '").append(dir).append("' && cp '").append(tmp)
                        .append("' '").append(dir.resolve(POLICY_FILENAME))
                        .append("' && chmod 644 '").append(dir.resolve(POLICY_FILENAME)).append("' && ");
            }
            sh.append("true");

            List<String> cmd = useGuiElevation && hasCommand("pkexec")
                    ? List.of("pkexec", "sh", "-c", sh.toString())
                    : List.of("sudo", "-n", "sh", "-c", sh.toString());
            ProcessResult res = runQuiet(cmd, 60);
            if (res.exitCode() == 0) {
                grantFlatpakChromePolicyAccess();
                List<Path> paths = targetDirs.stream().map(d -> d.resolve(POLICY_FILENAME)).toList();
                return new PolicyResult(
                        true,
                        origins,
                        mergedJson,
                        paths,
                        "Installed Chrome/Chromium Secure Context policy for " + origins.size()
                                + " origin(s). Restart Chrome to apply.",
                        manual);
            }
            return new PolicyResult(
                    false,
                    origins,
                    mergedJson,
                    List.of(),
                    "Policy requires admin elevation to write /etc/opt/chrome/policies/managed/" + POLICY_FILENAME
                            + " (rerun with --gui or sudo, or paste the command below).",
                    manual);
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // Best-effort cleanup
            }
        }
    }

    private static void grantFlatpakChromePolicyAccess() {
        if (!hasCommand("flatpak")) {
            return;
        }
        runQuiet(List.of("flatpak", "override", "--user",
                "--filesystem=/etc/opt/chrome/policies:ro", "com.google.Chrome"), 10);
    }

    private static PolicyResult installMacPolicy(
            List<String> origins,
            String policyJson,
            Map<String, String> manual) {
        List<String> cmd = new ArrayList<>();
        cmd.add("defaults");
        cmd.add("write");
        cmd.add("com.google.Chrome");
        cmd.add(POLICY_KEY);
        cmd.add("-array");
        cmd.addAll(origins);
        ProcessResult res = runQuiet(cmd, 15);
        if (res.exitCode() == 0) {
            return new PolicyResult(
                    true,
                    origins,
                    policyJson,
                    List.of(),
                    "Configured macOS Chrome policy (" + POLICY_KEY + ") for " + origins.size()
                            + " origin(s). Restart Chrome to apply.",
                    manual);
        }
        return new PolicyResult(
                false,
                origins,
                policyJson,
                List.of(),
                "Could not run `defaults write com.google.Chrome` automatically (" + res.output() + ").",
                manual);
    }

    private static PolicyResult installWindowsPolicy(
            List<String> origins,
            String policyJson,
            Map<String, String> manual) {
        String keyPath = "HKLM\\SOFTWARE\\Policies\\Google\\Chrome\\" + POLICY_KEY;
        boolean allOk = true;
        for (int i = 0; i < origins.size(); i++) {
            ProcessResult res = runQuiet(List.of(
                    "reg", "add", keyPath, "/v", String.valueOf(i + 1), "/t", "REG_SZ", "/d", origins.get(i), "/f"), 15);
            if (res.exitCode() != 0) {
                allOk = false;
                break;
            }
        }
        if (allOk) {
            return new PolicyResult(
                    true,
                    origins,
                    policyJson,
                    List.of(),
                    "Installed Windows Chrome registry policy (" + keyPath + ") for " + origins.size()
                            + " origin(s). Restart Chrome to apply.",
                    manual);
        }
        return new PolicyResult(
                false,
                origins,
                policyJson,
                List.of(),
                "Windows registry policy requires an Administrator PowerShell prompt (run the command below).",
                manual);
    }

    /** Extract registered peer hosts/IPs from {@code ~/.kompile/sync/peers/*.json} (or legacy {@code peer/peers.json}). */
    public static List<String> readRegisteredPeerHosts(Path homeDir) {
        if (homeDir == null) {
            return List.of();
        }
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        Path syncPeersDir = homeDir.resolve("sync").resolve("peers");
        if (Files.isDirectory(syncPeersDir)) {
            try (var stream = Files.list(syncPeersDir)) {
                List<Path> files = stream
                        .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                        .sorted()
                        .toList();
                for (Path file : files) {
                    try {
                        JsonNode p = MAPPER.readTree(file.toFile());
                        addHostFromAddress(hosts, p.path("address").asText(""));
                        addHostFromAddress(hosts, p.path("remoteAddress").asText(""));
                        String host = p.path("remoteHostname").asText("").trim();
                        if (!host.isEmpty()) {
                            hosts.add(host);
                        }
                    } catch (IOException ignored) {
                        // Skip malformed peer record.
                    }
                }
            } catch (IOException ignored) {
                // Non-fatal.
            }
        }
        Path peersFile = homeDir.resolve("peer").resolve("peers.json");
        if (Files.isRegularFile(peersFile)) {
            try {
                JsonNode root = MAPPER.readTree(peersFile.toFile());
                JsonNode peers = root.isArray() ? root : root.path("peers");
                if (peers.isArray()) {
                    for (JsonNode p : peers) {
                        addHostFromAddress(hosts, p.path("address").asText(""));
                        addHostFromAddress(hosts, p.path("remoteAddress").asText(""));
                        String host = p.path("remoteHostname").asText("").trim();
                        if (!host.isEmpty()) {
                            hosts.add(host);
                        }
                    }
                } else if (peers.isObject()) {
                    peers.fields().forEachRemaining(entry -> {
                        JsonNode p = entry.getValue();
                        addHostFromAddress(hosts, p.path("address").asText(""));
                        addHostFromAddress(hosts, p.path("remoteAddress").asText(""));
                        String host = p.path("remoteHostname").asText("").trim();
                        if (!host.isEmpty()) {
                            hosts.add(host);
                        }
                    });
                }
            } catch (IOException ignored) {
                // Non-fatal: peer registry is optional.
            }
        }
        return List.copyOf(hosts);
    }

    /** Resolve a registered peer name from {@code ~/.kompile/sync/peers/*.json} to its host/IP. */
    public static String resolveRegisteredPeerHost(Path homeDir, String peerName) {
        if (homeDir == null || peerName == null || peerName.isBlank()) {
            return null;
        }
        String needle = peerName.trim().toLowerCase(Locale.ROOT);
        Path syncPeersDir = homeDir.resolve("sync").resolve("peers");
        if (Files.isDirectory(syncPeersDir)) {
            try (var stream = Files.list(syncPeersDir)) {
                List<Path> files = stream
                        .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                        .sorted()
                        .toList();
                for (Path file : files) {
                    try {
                        String fileName = file.getFileName().toString();
                        String stem = fileName.substring(0, fileName.length() - ".json".length()).toLowerCase(Locale.ROOT);
                        JsonNode p = MAPPER.readTree(file.toFile());
                        String name = p.path("name").asText("").trim().toLowerCase(Locale.ROOT);
                        String hostname = p.path("remoteHostname").asText("").trim().toLowerCase(Locale.ROOT);
                        if (needle.equals(stem) || needle.equals(name) || needle.equals(hostname)) {
                            String host = extractHost(p.path("address").asText(""));
                            if (host != null) {
                                return host;
                            }
                            String remoteAddr = extractHost(p.path("remoteAddress").asText(""));
                            if (remoteAddr != null) {
                                return remoteAddr;
                            }
                        }
                    } catch (IOException ignored) {
                        // Skip unreadable record.
                    }
                }
            } catch (IOException ignored) {
                // Fall through to legacy peers.json.
            }
        }
        Path peersFile = homeDir.resolve("peer").resolve("peers.json");
        if (!Files.isRegularFile(peersFile)) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(peersFile.toFile());
            JsonNode peers = root.isArray() ? root : root.path("peers");
            if (peers.isArray()) {
                for (JsonNode p : peers) {
                    String name = p.path("name").asText("").trim().toLowerCase(Locale.ROOT);
                    String hostname = p.path("remoteHostname").asText("").trim().toLowerCase(Locale.ROOT);
                    if (needle.equals(name) || needle.equals(hostname)) {
                        String host = extractHost(p.path("address").asText(""));
                        if (host != null) {
                            return host;
                        }
                        String remoteAddr = extractHost(p.path("remoteAddress").asText(""));
                        if (remoteAddr != null) {
                            return remoteAddr;
                        }
                    }
                }
            } else if (peers.isObject()) {
                var fields = peers.fields();
                while (fields.hasNext()) {
                    var entry = fields.next();
                    String key = entry.getKey().trim().toLowerCase(Locale.ROOT);
                    JsonNode p = entry.getValue();
                    String name = p.path("name").asText("").trim().toLowerCase(Locale.ROOT);
                    String hostname = p.path("remoteHostname").asText("").trim().toLowerCase(Locale.ROOT);
                    if (needle.equals(key) || needle.equals(name) || needle.equals(hostname)) {
                        String host = extractHost(p.path("address").asText(""));
                        if (host != null) {
                            return host;
                        }
                        String remoteAddr = extractHost(p.path("remoteAddress").asText(""));
                        if (remoteAddr != null) {
                            return remoteAddr;
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            return null;
        }
        return null;
    }

    private static void addHostFromAddress(Set<String> out, String addr) {
        String host = extractHost(addr);
        if (host != null && !host.isBlank()) {
            out.add(host);
        }
    }

    static String extractHost(String addr) {
        if (addr == null || addr.isBlank()) {
            return null;
        }
        String trimmed = addr.trim();
        try {
            URI uri = URI.create(trimmed.contains("://") ? trimmed : "tcp://" + trimmed);
            String host = uri.getHost();
            return (host == null || host.isBlank()) ? null : host;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static boolean isLoopback(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "[::1]".equals(h);
    }

    private static boolean hasCommand(String cmd) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return false;
        }
        for (String dir : path.split(File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, cmd))) {
                return true;
            }
        }
        return false;
    }

    private record ProcessResult(int exitCode, String output) {
    }

    private static ProcessResult runQuiet(List<String> cmd, int timeoutSeconds) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            byte[] bytes = p.getInputStream().readAllBytes();
            boolean done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return new ProcessResult(-1, "timed out");
            }
            return new ProcessResult(p.exitValue(), new String(bytes, StandardCharsets.UTF_8).trim());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new ProcessResult(-1, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }
}
