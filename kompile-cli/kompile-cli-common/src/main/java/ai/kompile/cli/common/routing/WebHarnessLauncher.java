/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.routing;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, zero-Spring helper shared across Kompile surfaces to detect and idempotently launch
 * the Kompile Web Harness ({@code kompile chat --web --web-port 0}) or standalone companion modules
 * (Contextual Intelligence :8083 and Coding Tools :8084) on demand.
 */
public final class WebHarnessLauncher {

    public static final Duration DEFAULT_LAUNCH_TIMEOUT = Duration.ofSeconds(25);
    public static final Duration DEFAULT_COMPANION_LAUNCH_TIMEOUT = Duration.ofSeconds(35);
    private static final long POLL_INTERVAL_MS = 350L;
    private static final Pattern LOCAL_URL_PATTERN = Pattern.compile("(https?://(?:localhost|127\\.0\\.0\\.1):[0-9]{2,5})");
    private static final Object LAUNCH_LOCK = new Object();
    private static final Object COMPANION_LAUNCH_LOCK = new Object();

    public record LaunchResult(
            boolean ok,
            boolean started,
            String chatUrl,
            String chatSettingsUrl,
            String chatSourcesUrl,
            String error
    ) {
        public static LaunchResult running(String baseUrl, boolean started) {
            String normalized = normalizeBaseUrl(baseUrl);
            return new LaunchResult(
                    true,
                    started,
                    normalized,
                    normalized + "/#/settings",
                    normalized + "/#/sources",
                    null
            );
        }

        public static LaunchResult failure(String error) {
            return new LaunchResult(false, false, "", "", "", error);
        }
    }

    public record CompanionLaunchResult(
            boolean ok,
            boolean started,
            String module,
            String url,
            String error
    ) {
        public static CompanionLaunchResult running(String module, String url, boolean started) {
            String normalizedUrl = normalizeBaseUrl(url);
            return new CompanionLaunchResult(true, started, module, normalizedUrl != null ? normalizedUrl : "", null);
        }

        public static CompanionLaunchResult failure(String module, String error) {
            return new CompanionLaunchResult(false, false, module, "", error);
        }
    }

    private WebHarnessLauncher() {}

    /**
     * Returns whether both the {@code kompile} CLI launcher and an installed Web Harness artifact
     * ({@code kompile-chat-harness.jar}, {@code kompile-chat.jar}, or native {@code bin/kompile-chat})
     * are available locally.
     */
    public static boolean isInstalled() {
        return isInstalled(KompileHome.homeDirectory().toPath(), resolveKompileBinary());
    }

    static boolean isInstalled(Path kompileHome, Path cliBinary) {
        if (cliBinary == null || !Files.isExecutable(cliBinary)) {
            return false;
        }
        if (kompileHome == null) {
            return false;
        }
        Path lib = kompileHome.resolve("lib");
        Path bin = kompileHome.resolve("bin");
        return Files.isRegularFile(lib.resolve("kompile-chat-harness.jar"))
                || Files.isRegularFile(lib.resolve("kompile-chat.jar"))
                || Files.isExecutable(bin.resolve("kompile-chat"))
                || Files.isExecutable(bin.resolve("kompile-chat-harness"));
    }

    /**
     * Discovers the active Web Harness URL from explicit overrides ({@code kompile.chat.url} /
     * {@code KOMPILE_CHAT_URL}) or live {@link InstanceRegistry} entries, or returns {@code null}
     * if no Web Harness is currently running.
     */
    public static String discoverLiveUrl() {
        String prop = System.getProperty("kompile.chat.url");
        if (prop != null && !prop.isBlank()) {
            return normalizeBaseUrl(prop);
        }
        String env = System.getenv("KOMPILE_CHAT_URL");
        if (env != null && !env.isBlank()) {
            return normalizeBaseUrl(env);
        }
        return discoverLiveUrl(KompileHome.homeDirectory().toPath());
    }

    static String discoverLiveUrl(Path kompileHome) {
        if (kompileHome == null) {
            return null;
        }
        try {
            List<InstanceInfo> live = new ArrayList<>(InstanceRegistry.listLiveWebInstances(kompileHome));
            live.removeIf(info -> info == null || info.getUrl() == null || info.getUrl().isBlank());
            if (live.isEmpty()) {
                return null;
            }
            live.sort(Comparator.comparing(
                    (InstanceInfo info) -> info.getStartedAt() == null ? Instant.EPOCH : info.getStartedAt())
                    .reversed());
            return normalizeBaseUrl(live.get(0).getUrl());
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Idempotently ensures a Web Harness instance is running. If one is already live, returns it
     * immediately without spawning another process; otherwise launches
     * {@code kompile chat --web --web-port 0} and waits up to {@code timeout} for it to register.
     */
    public static LaunchResult launchIfNeeded(Duration timeout) {
        Duration effectiveTimeout = timeout != null && !timeout.isNegative() && !timeout.isZero()
                ? timeout
                : DEFAULT_LAUNCH_TIMEOUT;
        synchronized (LAUNCH_LOCK) {
            String existing = discoverLiveUrl();
            if (existing != null) {
                return LaunchResult.running(existing, false);
            }
            Path kompileHome = KompileHome.homeDirectory().toPath();
            Path cliBinary = resolveKompileBinary();
            if (!isInstalled(kompileHome, cliBinary)) {
                return LaunchResult.failure(
                        "Kompile Web Harness is not installed. Run 'kompile install chat-harness' or start 'kompile chat --web' from a terminal.");
            }
            return spawnAndWait(kompileHome, cliBinary, effectiveTimeout);
        }
    }

    private static LaunchResult spawnAndWait(Path kompileHome, Path cliBinary, Duration timeout) {
        Path logDir = kompileHome.resolve("logs");
        Path logFile = logDir.resolve("web-harness-launch.log");
        try {
            Files.createDirectories(logDir);
            ProcessBuilder pb = new ProcessBuilder(
                    cliBinary.toString(),
                    "chat",
                    "--web",
                    "--web-port",
                    "0"
            );
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
            Process process = pb.start();

            long deadlineMs = System.currentTimeMillis() + timeout.toMillis();
            while (System.currentTimeMillis() < deadlineMs) {
                String live = discoverLiveUrl(kompileHome);
                if (live != null) {
                    return LaunchResult.running(live, true);
                }
                String parsedUrl = extractUrlFromLog(logFile);
                if (parsedUrl != null && !process.isAlive()) {
                    return LaunchResult.running(parsedUrl, true);
                }
                if (!process.isAlive()) {
                    int code = process.exitValue();
                    String tail = readLogTail(logFile);
                    if (code == 0) {
                        String postExit = discoverLiveUrl(kompileHome);
                        if (postExit != null) {
                            return LaunchResult.running(postExit, true);
                        }
                        if (parsedUrl != null) {
                            return LaunchResult.running(parsedUrl, true);
                        }
                    }
                    return LaunchResult.failure("Web Harness exited (code " + code + ")"
                            + (tail.isBlank() ? "" : ": " + tail));
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return LaunchResult.failure("Interrupted while waiting for Web Harness to start");
                }
            }

            String lastCheck = discoverLiveUrl(kompileHome);
            if (lastCheck != null) {
                return LaunchResult.running(lastCheck, true);
            }
            String parsedUrl = extractUrlFromLog(logFile);
            if (parsedUrl != null) {
                return LaunchResult.running(parsedUrl, true);
            }
            String tail = readLogTail(logFile);
            return LaunchResult.failure("Timed out waiting for Web Harness to start"
                    + (tail.isBlank() ? "" : " (" + tail + ")"));
        } catch (IOException e) {
            return LaunchResult.failure("Failed to launch Web Harness: " + e.getMessage());
        }
    }

    static Path resolveKompileBinary() {
        String configured = System.getProperty("kompile.cli.binary");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("KOMPILE_CLI_BINARY");
        }
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured.trim()).toAbsolutePath().normalize();
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        Path homeBin = ai.kompile.cli.common.util.KompileCliLauncher
                .resolveInstalledLauncher(KompileHome.homeDirectory().toPath());
        if (homeBin != null) {
            return homeBin;
        }
        return ai.kompile.cli.common.util.KompileCliLauncher.findLauncherOnPath();
    }

    static String extractUrlFromLog(Path logFile) {
        if (logFile == null || !Files.isRegularFile(logFile)) {
            return null;
        }
        try {
            String content = Files.readString(logFile, StandardCharsets.UTF_8);
            Matcher m = LOCAL_URL_PATTERN.matcher(content);
            String found = null;
            while (m.find()) {
                found = m.group(1);
            }
            return normalizeBaseUrl(found);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static String readLogTail(Path logFile) {
        if (logFile == null || !Files.isRegularFile(logFile)) {
            return "";
        }
        try {
            List<String> lines = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i).trim();
                if (!line.isEmpty()) {
                    return line.length() > 200 ? line.substring(0, 200) + "..." : line;
                }
            }
            return "";
        } catch (IOException ignored) {
            return "";
        }
    }

    /**
     * Idempotently ensures a standalone companion module ({@code contextual-intelligence} or
     * {@code coding-tools}) is running. If already reachable, returns its active URL immediately
     * without spawning a duplicate process.
     */
    public static CompanionLaunchResult launchCompanionIfNeeded(String module, Duration timeout) {
        String normalizedModule = normalizeCompanionModule(module);
        if (normalizedModule == null) {
            return CompanionLaunchResult.failure(
                    module == null ? "" : module,
                    "Unsupported companion module '" + module
                            + "'. Expected 'contextual-intelligence', 'coding-tools', or 'kourier'.");
        }
        Duration effectiveTimeout = timeout != null && !timeout.isNegative() && !timeout.isZero()
                ? timeout
                : DEFAULT_COMPANION_LAUNCH_TIMEOUT;
        synchronized (COMPANION_LAUNCH_LOCK) {
            String existing = activeCompanionUrl(CompanionModuleDetector.detect(), normalizedModule);
            if (existing != null) {
                return CompanionLaunchResult.running(normalizedModule, existing, false);
            }
            Path kompileHome = KompileHome.homeDirectory().toPath();
            List<String> command = buildCompanionCommand(kompileHome, normalizedModule);
            if (command == null || command.isEmpty()) {
                return CompanionLaunchResult.failure(
                        normalizedModule,
                        "Companion module '" + normalizedModule + "' is not installed. Run 'kompile install "
                                + normalizedModule + "'.");
            }
            return spawnCompanionAndWait(kompileHome, normalizedModule, command, effectiveTimeout);
        }
    }

    public static String normalizeCompanionModule(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE.equals(norm) || "ci".equals(norm) || "graphs".equals(norm)) {
            return CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE;
        }
        if (CompanionModuleDetector.CODING_TOOLS_MODULE.equals(norm) || "code".equals(norm)) {
            return CompanionModuleDetector.CODING_TOOLS_MODULE;
        }
        if (CompanionModuleDetector.KOURIER_MODULE.equals(norm) || "inbox".equals(norm)
                || "calendar".equals(norm) || "schedule".equals(norm)) {
            return CompanionModuleDetector.KOURIER_MODULE;
        }
        return null;
    }

    static String activeCompanionUrl(CompanionModuleDetector.Status status, String normalizedModule) {
        if (status == null || normalizedModule == null) {
            return null;
        }
        if (CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE.equals(normalizedModule)) {
            return normalizeBaseUrl(status.activeContextualIntelligenceUrl());
        }
        if (CompanionModuleDetector.CODING_TOOLS_MODULE.equals(normalizedModule)) {
            return normalizeBaseUrl(status.activeCodingToolsUrl());
        }
        if (CompanionModuleDetector.KOURIER_MODULE.equals(normalizedModule)) {
            return normalizeBaseUrl(status.activeKourierUrl());
        }
        return null;
    }

    static List<String> buildCompanionCommand(Path kompileHome, String normalizedModule) {
        return buildCompanionCommand(kompileHome, normalizedModule, isWindowsOs());
    }

    static List<String> buildCompanionCommand(Path kompileHome, String normalizedModule, boolean windows) {
        if (kompileHome == null || normalizedModule == null) {
            return null;
        }
        boolean isCi = CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE.equals(normalizedModule);
        boolean isKourier = CompanionModuleDetector.KOURIER_MODULE.equals(normalizedModule);
        String binName = isCi ? "kompile-contextual-intelligence"
                : (isKourier ? "kompile-kourier" : "kompile-coding-tools");
        String jarName = isCi
                ? CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_JAR
                : (isKourier ? CompanionModuleDetector.KOURIER_JAR : CompanionModuleDetector.CODING_TOOLS_JAR);
        Path binDir = kompileHome.resolve("bin");
        Path wrapper = binDir.resolve(binName).toAbsolutePath().normalize();
        Path windowsExe = binDir.resolve(binName + ".exe").toAbsolutePath().normalize();
        Path windowsCmd = binDir.resolve(binName + ".cmd").toAbsolutePath().normalize();
        Path jar = kompileHome.resolve("lib").resolve(jarName).toAbsolutePath().normalize();

        List<String> command = new ArrayList<>();
        if (windows) {
            // On Windows, bin/<name> is an extensionless POSIX bash script that fails CreateProcess
            // with error=193. Prefer a real native .exe, then launch lib/<name>.jar directly via Java,
            // and only fall back to cmd.exe /c bin/<name>.cmd when no JAR is present.
            if (Files.isRegularFile(windowsExe)) {
                command.add(windowsExe.toString());
            } else if (Files.isRegularFile(jar)) {
                command.add(resolveJavaBinary(true));
                command.add("-Dkompile.dist.home=" + kompileHome.toAbsolutePath().normalize());
                command.add("-jar");
                command.add(jar.toString());
            } else if (Files.isRegularFile(windowsCmd)) {
                command.add("cmd.exe");
                command.add("/c");
                command.add(windowsCmd.toString());
            } else {
                return null;
            }
        } else if (Files.isExecutable(wrapper)) {
            command.add(wrapper.toString());
        } else if (Files.isRegularFile(jar)) {
            command.add(resolveJavaBinary(false));
            command.add("-jar");
            command.add(jar.toString());
        } else {
            return null;
        }

        if (isCi) {
            Path dbPath = kompileHome.resolve("data").resolve("contextual-intelligence-db").toAbsolutePath().normalize();
            command.add("--spring.datasource.url=jdbc:h2:file:" + dbPath
                    + ";DB_CLOSE_DELAY=-1;AUTO_RECONNECT=TRUE;AUTO_SERVER=TRUE");
        }
        if (isCurrentProcessHttps()) {
            Path keystore = kompileHome.resolve("certs").resolve("kompile-web.p12").toAbsolutePath().normalize();
            if (Files.isRegularFile(keystore)) {
                command.add("--server.ssl.enabled=true");
                command.add("--server.ssl.key-store=" + keystore);
                command.add("--server.ssl.key-store-type=PKCS12");
                command.add("--server.ssl.key-store-password=kompile-web-local");
                command.add("--server.ssl.key-alias=kompile-web");
            }
        }
        return command;
    }

    private static boolean isCurrentProcessHttps() {
        String prop = System.getProperty("server.ssl.enabled");
        if ("true".equalsIgnoreCase(prop)) {
            return true;
        }
        String cmd = System.getProperty("sun.java.command", "");
        return cmd.contains("--server.ssl.enabled=true");
    }

    private static boolean isWindowsOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static String resolveJavaBinary(boolean windows) {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path candidate = Path.of(javaHome, "bin", windows ? "java.exe" : "java");
            if (Files.isRegularFile(candidate) && (windows || Files.isExecutable(candidate))) {
                return candidate.toString();
            }
        }
        return windows ? "java.exe" : "java";
    }

    private static CompanionLaunchResult spawnCompanionAndWait(
            Path kompileHome,
            String normalizedModule,
            List<String> command,
            Duration timeout) {
        Path logDir = kompileHome.resolve("logs");
        Path logFile = logDir.resolve(normalizedModule + "-launch.log");
        try {
            Files.createDirectories(logDir);
            if (CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE.equals(normalizedModule)) {
                Files.createDirectories(kompileHome.resolve("data"));
            }
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
            Process process = pb.start();

            long deadlineMs = System.currentTimeMillis() + timeout.toMillis();
            while (System.currentTimeMillis() < deadlineMs) {
                String live = activeCompanionUrl(CompanionModuleDetector.detect(), normalizedModule);
                if (live != null) {
                    return CompanionLaunchResult.running(normalizedModule, live, true);
                }
                if (!process.isAlive()) {
                    int code = process.exitValue();
                    String tail = readLogTail(logFile);
                    String postExit = activeCompanionUrl(CompanionModuleDetector.detect(), normalizedModule);
                    if (postExit != null) {
                        return CompanionLaunchResult.running(normalizedModule, postExit, true);
                    }
                    return CompanionLaunchResult.failure(
                            normalizedModule,
                            "Companion '" + normalizedModule + "' exited (code " + code + ")"
                                    + (tail.isBlank() ? "" : ": " + tail));
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return CompanionLaunchResult.failure(
                            normalizedModule,
                            "Interrupted while waiting for companion '" + normalizedModule + "' to start");
                }
            }

            String lastCheck = activeCompanionUrl(CompanionModuleDetector.detect(), normalizedModule);
            if (lastCheck != null) {
                return CompanionLaunchResult.running(normalizedModule, lastCheck, true);
            }
            String tail = readLogTail(logFile);
            return CompanionLaunchResult.failure(
                    normalizedModule,
                    "Timed out waiting for companion '" + normalizedModule + "' to start"
                            + (tail.isBlank() ? "" : " (" + tail + ")"));
        } catch (IOException e) {
            return CompanionLaunchResult.failure(
                    normalizedModule,
                    "Failed to launch companion '" + normalizedModule + "': " + e.getMessage());
        }
    }

    public static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isBlank() ? null : trimmed;
    }

    /**
     * Rewrites a loopback sibling URL (e.g. {@code http://localhost:8085/#/inbox}) so it follows
     * the incoming HTTP request's host while preserving the target companion's own scheme (so
     * plain-HTTP companions on direct LAN/Tailscale ports stay {@code http://} with zero TLS
     * certificate mismatches even when the caller arrived over HTTPS). Explicitly configured
     * non-loopback URLs and already-relative URLs ({@code /...}, {@code #/...}) are returned unchanged.
     */
    public static String rewriteLoopbackUrlForRequest(String rawUrl, String requestScheme, String requestHost) {
        if (rawUrl == null || rawUrl.isBlank() || requestHost == null || requestHost.isBlank()) {
            return rawUrl;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.startsWith("/") || trimmed.startsWith("#")) {
            return rawUrl;
        }
        java.net.URI uri;
        try {
            uri = java.net.URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return rawUrl;
        }
        String targetHost = uri.getHost();
        String targetScheme = uri.getScheme();
        if (targetHost == null || targetHost.isBlank() || targetScheme == null || targetScheme.isBlank()) {
            return rawUrl;
        }
        if (!isLoopbackHost(targetHost)) {
            return rawUrl;
        }
        String cleanReqHost = stripBrackets(requestHost.trim());
        boolean sameHost = cleanReqHost.equalsIgnoreCase(stripBrackets(targetHost));
        if (cleanReqHost.isEmpty() || sameHost) {
            return rawUrl;
        }
        String formattedHost = cleanReqHost.contains(":") ? "[" + cleanReqHost + "]" : cleanReqHost;
        StringBuilder sb = new StringBuilder();
        sb.append(targetScheme).append("://").append(formattedHost);
        if (uri.getPort() >= 0) {
            sb.append(':').append(uri.getPort());
        }
        if (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) {
            sb.append(uri.getRawPath());
        }
        if (uri.getRawQuery() != null) {
            sb.append('?').append(uri.getRawQuery());
        }
        if (uri.getRawFragment() != null) {
            sb.append('#').append(uri.getRawFragment());
        }
        return sb.toString();
    }

    private static boolean isLoopbackHost(String host) {
        String h = stripBrackets(host).toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h)) {
            return true;
        }
        return h.startsWith("127.") && h.matches("^127(\\.[0-9]{1,3}){3}$");
    }

    private static String stripBrackets(String host) {
        if (host == null) {
            return "";
        }
        if (host.startsWith("[") && host.endsWith("]") && host.length() >= 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
