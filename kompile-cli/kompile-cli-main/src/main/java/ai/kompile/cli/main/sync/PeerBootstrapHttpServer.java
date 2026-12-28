/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure-JDK HTTP server for bootstrapping a fresh machine from an existing Kompile install
 * or repository checkout — zero external dependencies and no SSH required.
 *
 * <p>Serves an explicit allowlist only: {@code /install.sh}, discovered distribution archives
 * under {@code /dist/<filename>}, and their {@code .sha256} sidecars (auto-computed if absent).
 * Never exposes peer identity keys, passwords, or tokens.</p>
 */
public final class PeerBootstrapHttpServer implements AutoCloseable {

    private static final Pattern ARCHIVE_NAME_PATTERN = Pattern.compile(
            "^kompile-dist-(.+)-(cli-harness|cli-only|cli-remote|full|local-runtime|local|hosted|cpu-intel|cpu-arm|cuda|amd-zluda)-([A-Za-z0-9._-]+)\\.(tar\\.gz|zip)$");

    public record ServedArchive(
            String filename,
            Path file,
            long size,
            String sha256,
            String version,
            String variant,
            String lane,
            String extension) {

        public boolean isStandardName() {
            return version != null && variant != null && lane != null;
        }
    }

    private sealed interface Route permits FileRoute, BytesRoute {
        String contentType();
        long contentLength() throws IOException;
        void writeTo(OutputStream out) throws IOException;
    }

    private record FileRoute(Path file, String contentType) implements Route {
        @Override public long contentLength() throws IOException { return Files.size(file); }
        @Override public void writeTo(OutputStream out) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                in.transferTo(out);
            }
        }
    }

    private record BytesRoute(byte[] bytes, String contentType) implements Route {
        @Override public long contentLength() { return bytes.length; }
        @Override public void writeTo(OutputStream out) throws IOException { out.write(bytes); }
    }

    private final HttpServer server;
    private final ExecutorService executor;
    private final String bindHost;
    private final int boundPort;
    private final String advertisedHost;
    private final Path installScript;
    private final Path windowsInstallScript;
    private final List<ServedArchive> archives;
    private final Map<String, Route> routes;

    private PeerBootstrapHttpServer(HttpServer server,
                                    ExecutorService executor,
                                    String bindHost,
                                    String advertisedHost,
                                    Path installScript,
                                    Path windowsInstallScript,
                                    List<ServedArchive> archives,
                                    Map<String, Route> routes) {
        this.server = server;
        this.executor = executor;
        this.bindHost = bindHost;
        this.boundPort = server.getAddress().getPort();
        this.advertisedHost = advertisedHost;
        this.installScript = installScript;
        this.windowsInstallScript = windowsInstallScript;
        this.archives = List.copyOf(archives);
        this.routes = Map.copyOf(routes);
    }

    /**
     * Resolves {@code install.sh} (and optional {@code install.ps1}) and one or more distribution
     * archives, then starts a bounded read-only HTTP server serving only those allowlisted files.
     */
    public static PeerBootstrapHttpServer start(String bindHost,
                                                int port,
                                                Path archiveOrDir,
                                                Path explicitInstallScript,
                                                String preferredVariant,
                                                String explicitAdvertiseHost,
                                                Path workingDir) throws IOException {
        Path wd = (workingDir == null ? Path.of(System.getProperty("user.dir")) : workingDir)
                .toAbsolutePath().normalize();
        Path repoRoot = findRepoRoot(wd);

        Path installScript = resolveInstallScript(explicitInstallScript, archiveOrDir, wd, repoRoot);
        Path windowsInstallScript = resolveOptionalWindowsInstallScript(installScript, archiveOrDir, wd, repoRoot);
        List<Path> archiveFiles = resolveArchives(archiveOrDir, preferredVariant, wd, repoRoot);
        if (archiveFiles.isEmpty()) {
            throw new IOException("No distribution archive (.tar.gz or .zip) found. "
                    + "Build one with `./build-dist.sh cli-harness --jars-only` or pass --archive <path>.");
        }

        List<ServedArchive> servedArchives = new ArrayList<>();
        Map<String, Route> routes = new LinkedHashMap<>();
        routes.put("/install.sh", new FileRoute(installScript, "text/x-shellscript; charset=utf-8"));
        if (windowsInstallScript != null) {
            routes.put("/install.ps1", new FileRoute(windowsInstallScript, "text/plain; charset=utf-8"));
        }

        for (Path archiveFile : archiveFiles) {
            Path realFile = archiveFile.toAbsolutePath().normalize();
            String filename = realFile.getFileName().toString();
            String sha256 = resolveSha256(realFile);
            long size = Files.size(realFile);
            ParsedArchiveName parsed = parseArchiveName(filename);

            ServedArchive served = new ServedArchive(
                    filename, realFile, size, sha256,
                    parsed != null ? parsed.version : null,
                    parsed != null ? parsed.variant : null,
                    parsed != null ? parsed.lane : null,
                    filename.endsWith(".tar.gz") ? "tar.gz" : "zip");
            servedArchives.add(served);

            String contentType = filename.endsWith(".zip") ? "application/zip" : "application/gzip";
            FileRoute archiveRoute = new FileRoute(realFile, contentType);
            byte[] shaBytes = (sha256 + "  " + filename + "\n").getBytes(StandardCharsets.UTF_8);
            BytesRoute shaRoute = new BytesRoute(shaBytes, "text/plain; charset=utf-8");

            routes.put("/dist/" + filename, archiveRoute);
            routes.put("/dist/" + filename + ".sha256", shaRoute);
            routes.put("/" + filename, archiveRoute);
            routes.put("/" + filename + ".sha256", shaRoute);
        }

        String effectiveBind = (bindHost == null || bindHost.isBlank()) ? "0.0.0.0" : bindHost.trim();
        HttpServer http = HttpServer.create(new InetSocketAddress(effectiveBind, port), 16);
        ExecutorService exec = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "kompile-bootstrap-http");
            t.setDaemon(true);
            return t;
        });
        http.setExecutor(exec);

        String advertised = resolveAdvertisedHost(explicitAdvertiseHost, effectiveBind);
        PeerBootstrapHttpServer instance = new PeerBootstrapHttpServer(
                http, exec, effectiveBind, advertised, installScript, windowsInstallScript, servedArchives, routes);
        http.createContext("/", instance::handle);
        http.start();
        return instance;
    }

    public int port() {
        return boundPort;
    }

    public String bindHost() {
        return bindHost;
    }

    public String advertisedHost() {
        return advertisedHost;
    }

    public Path installScript() {
        return installScript;
    }

    public Optional<Path> windowsInstallScript() {
        return Optional.ofNullable(windowsInstallScript);
    }

    public List<ServedArchive> archives() {
        return archives;
    }

    public String baseUrl() {
        return "http://" + formatHostForUrl(advertisedHost) + ":" + boundPort;
    }

    /** Primary archive used for constructing the copy-paste bootstrap command. */
    public ServedArchive primaryArchive() {
        return archives.get(0);
    }

    /** Returns the ready-to-paste one-line bootstrap command for another Linux/macOS host. */
    public String bootstrapCommand() {
        ServedArchive primary = primaryArchive();
        String base = baseUrl();
        if (primary.isStandardName()) {
            return "curl -fsSL " + base + "/install.sh | bash -s --"
                    + " --variant " + primary.variant()
                    + " --version " + primary.version()
                    + " --url " + base + "/dist";
        }
        String variantArg = (primary.variant() != null && !primary.variant().isBlank())
                ? " --variant " + primary.variant()
                : " --variant cli-harness";
        String versionArg = (primary.version() != null && !primary.version().isBlank())
                ? " --version " + primary.version()
                : " --version " + ai.kompile.cli.main.Info.getVersion();
        return "curl -fsSL " + base + "/install.sh | bash -s --"
                + variantArg + versionArg
                + " --archive-url " + base + "/dist/" + primary.filename();
    }

    /** Returns the ready-to-paste PowerShell bootstrap command for a Windows host when install.ps1 is served. */
    public Optional<String> windowsBootstrapCommand() {
        if (windowsInstallScript == null) {
            return Optional.empty();
        }
        ServedArchive primary = primaryArchive();
        String base = baseUrl();
        String variant = (primary.variant() != null && !primary.variant().isBlank())
                ? primary.variant() : "cli-harness";
        String version = (primary.version() != null && !primary.version().isBlank())
                ? primary.version() : ai.kompile.cli.main.Info.getVersion();
        return Optional.of("& ([scriptblock]::Create((irm " + base + "/install.ps1)))"
                + " -Variant " + variant
                + " -Version " + version
                + " -Url " + base + "/dist");
    }

    /**
     * Formats optional follow-up pairing commands when a local peer TLS identity exists
     * under {@code kompileHome/peer/identity}. Never prints or serves the token value.
     */
    public Optional<String> pairingInstructions(Path kompileHome, int peerListenPort) {
        if (kompileHome == null) {
            return Optional.empty();
        }
        Path identityDir = kompileHome.toAbsolutePath().normalize().resolve("peer").resolve("identity");
        Path p12 = identityDir.resolve("identity.p12");
        Path password = identityDir.resolve("password");
        Path token = identityDir.resolve("token");
        if (!Files.isRegularFile(p12) || !Files.isRegularFile(password)) {
            return Optional.empty();
        }
        try {
            String fingerprint = PeerTls.fingerprint(p12, password);
            int listenPort = peerListenPort > 0 ? peerListenPort : 7337;
            String host = formatHostForUrl(advertisedHost);
            StringBuilder sb = new StringBuilder();
            sb.append("After install finishes, pair the new box with this host (no SSH needed):\n");
            sb.append("  1. On this host (in another terminal):\n");
            sb.append("     kompile peer listen --bind 0.0.0.0 --port ").append(listenPort)
                    .append(" --allow-artifacts --yes\n");
            sb.append("  2. Copy ").append(token)
                    .append(" to a chmod-600 file on the new box through a trusted channel, then run:\n");
            sb.append("     kompile peer add this-box --address tls://").append(host).append(':').append(listenPort)
                    .append(" --fingerprint ").append(fingerprint)
                    .append(" --token-file /private/path/token --yes\n");
            sb.append("  3. Sync state and/or runtime artifacts directly over TLS:\n");
            sb.append("     kompile sync this-box --yes");
            return Optional.of(sb.toString());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                sendError(exchange, 405, "Method Not Allowed");
                return;
            }
            String rawPath = exchange.getRequestURI().getRawPath();
            if (rawPath == null || rawPath.contains("..") || rawPath.contains("\\") || rawPath.indexOf('\0') >= 0) {
                sendError(exchange, 404, "Not Found");
                return;
            }
            Route route = routes.get(rawPath);
            if (route == null) {
                sendError(exchange, 404, "Not Found");
                return;
            }
            long length = route.contentLength();
            exchange.getResponseHeaders().set("Content-Type", route.contentType());
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if ("HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(length));
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            exchange.sendResponseHeaders(200, length);
            try (OutputStream out = exchange.getResponseBody()) {
                route.writeTo(out);
            }
        } catch (IOException ignored) {
            // Client disconnect or broken pipe while streaming.
        } finally {
            exchange.close();
        }
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        byte[] body = (message + "\n").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Content-Length", String.valueOf(body.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private static Path findRepoRoot(Path startDir) {
        Path cur = startDir;
        for (int i = 0; i < 6 && cur != null; i++, cur = cur.getParent()) {
            if (SyncArtifactDeployer.isKompileRepo(cur)) {
                return cur;
            }
        }
        return SyncArtifactDeployer.detectLocalRepo(null);
    }

    private static Path resolveInstallScript(Path explicit, Path archiveOrDir, Path wd, Path repoRoot) throws IOException {
        if (explicit != null) {
            Path p = explicit.toAbsolutePath().normalize();
            if (!Files.isRegularFile(p)) {
                throw new IOException("Install script not found: " + p);
            }
            return p;
        }
        List<Path> candidates = new ArrayList<>();
        if (archiveOrDir != null) {
            Path base = Files.isDirectory(archiveOrDir) ? archiveOrDir : archiveOrDir.getParent();
            if (base != null) {
                candidates.add(base.resolve("install.sh"));
                if (base.getParent() != null) {
                    candidates.add(base.getParent().resolve("install.sh"));
                }
            }
        }
        if (repoRoot != null) {
            candidates.add(repoRoot.resolve("install.sh"));
        }
        candidates.add(wd.resolve("install.sh"));
        candidates.add(ai.kompile.cli.common.KompileHome.installDirectory().toPath().resolve("install.sh"));
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IOException("Could not locate install.sh (checked repo root, current directory, and install dir). "
                + "Pass --install-script <path/to/install.sh>.");
    }

    private static Path resolveOptionalWindowsInstallScript(Path installSh, Path archiveOrDir, Path wd, Path repoRoot) {
        List<Path> candidates = new ArrayList<>();
        if (installSh != null && installSh.getParent() != null) {
            candidates.add(installSh.getParent().resolve("install.ps1"));
        }
        if (archiveOrDir != null) {
            Path base = Files.isDirectory(archiveOrDir) ? archiveOrDir : archiveOrDir.getParent();
            if (base != null) {
                candidates.add(base.resolve("install.ps1"));
                if (base.getParent() != null) {
                    candidates.add(base.getParent().resolve("install.ps1"));
                }
            }
        }
        if (repoRoot != null) {
            candidates.add(repoRoot.resolve("install.ps1"));
        }
        candidates.add(wd.resolve("install.ps1"));
        candidates.add(ai.kompile.cli.common.KompileHome.installDirectory().toPath().resolve("install.ps1"));
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        return null;
    }

    private static List<Path> resolveArchives(Path archiveOrDir, String preferredVariant, Path wd, Path repoRoot) throws IOException {
        if (archiveOrDir != null) {
            Path p = archiveOrDir.toAbsolutePath().normalize();
            if (Files.isRegularFile(p)) {
                String name = p.getFileName().toString();
                if (!name.endsWith(".tar.gz") && !name.endsWith(".zip")) {
                    throw new IOException("Unsupported archive format (expected .tar.gz or .zip): " + p);
                }
                return List.of(p);
            }
            if (Files.isDirectory(p)) {
                return selectArchivesInDirectory(p, preferredVariant);
            }
            throw new IOException("Archive path does not exist: " + p);
        }
        List<Path> searchDirs = new ArrayList<>();
        if (repoRoot != null) {
            searchDirs.add(repoRoot.resolve("dist"));
        }
        searchDirs.add(wd.resolve("dist"));
        searchDirs.add(ai.kompile.cli.common.KompileHome.installDirectory().toPath().resolve("dist"));
        for (Path dir : searchDirs) {
            if (Files.isDirectory(dir)) {
                List<Path> found = selectArchivesInDirectory(dir, preferredVariant);
                if (!found.isEmpty()) {
                    return found;
                }
            }
        }
        return List.of();
    }

    static List<Path> selectArchivesInDirectory(Path dir, String preferredVariant) throws IOException {
        List<Path> all;
        try (Stream<Path> stream = Files.list(dir)) {
            all = stream.filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("kompile-dist-") && (n.endsWith(".tar.gz") || n.endsWith(".zip"));
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }
        if (all.isEmpty()) {
            return List.of();
        }
        String wantedVariant = (preferredVariant != null && !preferredVariant.isBlank())
                ? preferredVariant.trim().toLowerCase(Locale.ROOT)
                : null;
        if (wantedVariant != null) {
            List<Path> matching = all.stream()
                    .filter(p -> {
                        ParsedArchiveName parsed = parseArchiveName(p.getFileName().toString());
                        return parsed != null && wantedVariant.equalsIgnoreCase(parsed.variant);
                    })
                    .toList();
            if (matching.isEmpty()) {
                throw new IOException("No distribution archives matching variant '" + wantedVariant + "' in " + dir);
            }
            return orderArchives(matching);
        }
        // Default preference: slim cli-harness-any archives if present, else newest archive set.
        List<Path> harnessAny = all.stream()
                .filter(p -> {
                    ParsedArchiveName parsed = parseArchiveName(p.getFileName().toString());
                    return parsed != null && "cli-harness".equals(parsed.variant) && "any".equals(parsed.lane);
                })
                .toList();
        if (!harnessAny.isEmpty()) {
            return orderArchives(harnessAny);
        }
        return orderArchives(all);
    }

    private static List<Path> orderArchives(List<Path> candidates) {
        // Put .tar.gz before .zip (matches install.sh preference on Linux/macOS), newest first within ties.
        return candidates.stream()
                .sorted(Comparator
                        .comparingInt((Path p) -> p.getFileName().toString().endsWith(".tar.gz") ? 0 : 1)
                        .thenComparing(Comparator.comparingLong((Path p) -> {
                            try { return Files.getLastModifiedTime(p).toMillis(); }
                            catch (IOException e) { return 0L; }
                        }).reversed())
                        .thenComparing(p -> p.getFileName().toString()))
                .toList();
    }

    private static String resolveSha256(Path archiveFile) throws IOException {
        Path sidecar = archiveFile.resolveSibling(archiveFile.getFileName().toString() + ".sha256");
        if (Files.isRegularFile(sidecar)) {
            String raw = Files.readString(sidecar, StandardCharsets.UTF_8).trim();
            if (!raw.isEmpty()) {
                String token = raw.split("\\s+")[0].trim();
                if (token.matches("[A-Fa-f0-9]{64}")) {
                    return token.toLowerCase(Locale.ROOT);
                }
            }
        }
        return SyncInventoryScanner.sha256(archiveFile);
    }

    private record ParsedArchiveName(String version, String variant, String lane, String extension) { }

    static ParsedArchiveName parseArchiveName(String filename) {
        Matcher m = ARCHIVE_NAME_PATTERN.matcher(filename);
        if (!m.matches()) {
            return null;
        }
        return new ParsedArchiveName(m.group(1), m.group(2), m.group(3), m.group(4));
    }

    static String resolveAdvertisedHost(String explicitAdvertiseHost, String bindHost) {
        if (explicitAdvertiseHost != null && !explicitAdvertiseHost.isBlank()) {
            return explicitAdvertiseHost.trim();
        }
        if (bindHost != null && !bindHost.isBlank()
                && !"0.0.0.0".equals(bindHost) && !"::".equals(bindHost) && !"[::]".equals(bindHost)) {
            return bindHost;
        }
        String detected = detectReachableIpv4();
        return detected != null ? detected : "<this-box>";
    }

    private static String detectReachableIpv4() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface iface = ifaces.nextElement();
                if (!iface.isUp() || iface.isLoopback() || iface.isVirtual()) {
                    continue;
                }
                String name = iface.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("docker") || name.startsWith("br-") || name.startsWith("veth")) {
                    continue;
                }
                Enumeration<InetAddress> addrs = iface.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (name.startsWith("tailscale") || ip.startsWith("100.")) {
                        return ip;
                    }
                    if (fallback == null) {
                        fallback = ip;
                    }
                }
            }
        } catch (IOException ignored) {
            // Fall back below.
        }
        return fallback;
    }

    private static String formatHostForUrl(String host) {
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]";
        }
        return host;
    }
}
