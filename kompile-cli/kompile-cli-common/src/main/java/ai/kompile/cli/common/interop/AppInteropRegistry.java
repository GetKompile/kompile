/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.interop;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.interop.mcp.HarnessMcpClient;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.WebHarnessLauncher;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Unified, zero-Spring cross-application discovery and lifecycle registry shared by the
 * Web Harness and every standalone Kompile sub-application.
 *
 * <p>Provides one canonical {@link InteropTopology} snapshot, symmetric on-demand peer
 * launching ({@link #launch(KompileAppId, Duration)}), and backward-compatible payload
 * helpers for legacy {@code /api/config} and {@code /api/service-endpoints} controllers.</p>
 */
public final class AppInteropRegistry {

    public static final Duration DEFAULT_LAUNCH_TIMEOUT = WebHarnessLauncher.DEFAULT_COMPANION_LAUNCH_TIMEOUT;
    public static final String MODEL_STAGING_URL_PROPERTY = "kompile.model-staging.url";
    public static final String MODEL_STAGING_URL_ENV = "KOMPILE_MODEL_STAGING_URL";
    private static final long POLL_INTERVAL_MS = 350L;
    private static final long STAGING_PROBE_CACHE_MS = 3_000L;
    private static final Object CRAWL_LAUNCH_LOCK = new Object();
    private static final Object STAGING_LAUNCH_LOCK = new Object();
    private static volatile long lastStagingProbeAtMs = 0L;
    private static volatile boolean lastStagingProbeOk = false;

    public record AppPeerStatus(
            String appId,
            String displayName,
            String shortLabel,
            String icon,
            boolean installed,
            boolean running,
            boolean self,
            boolean launchable,
            String url,
            String source,
            Map<String, String> deepLinks,
            String installHint
    ) {
        /** Returns a copy whose loopback URLs follow the incoming request's scheme and host. */
        public AppPeerStatus forRequest(String requestScheme, String requestHost) {
            if (requestHost == null || requestHost.isBlank()) {
                return this;
            }
            String rewrittenUrl = WebHarnessLauncher.rewriteLoopbackUrlForRequest(url, requestScheme, requestHost);
            Map<String, String> rewrittenLinks = rewriteDeepLinks(deepLinks, requestScheme, requestHost);
            if (java.util.Objects.equals(rewrittenUrl, url) && rewrittenLinks.equals(deepLinks)) {
                return this;
            }
            return new AppPeerStatus(
                    appId, displayName, shortLabel, icon, installed, running, self, launchable,
                    rewrittenUrl, source, rewrittenLinks, installHint);
        }
    }

    public record InteropTopology(
            String selfAppId,
            boolean harnessMcpAvailable,
            List<AppPeerStatus> peers,
            Map<String, String> routes
    ) {
        public AppPeerStatus peer(KompileAppId appId) {
            if (appId == null || peers == null) {
                return null;
            }
            for (AppPeerStatus p : peers) {
                if (appId.id().equals(p.appId())) {
                    return p;
                }
            }
            return null;
        }

        /** Returns a copy whose peer loopback URLs follow the incoming request's scheme and host. */
        public InteropTopology forRequest(String requestScheme, String requestHost) {
            if (requestHost == null || requestHost.isBlank() || peers == null || peers.isEmpty()) {
                return this;
            }
            List<AppPeerStatus> rewritten = new ArrayList<>(peers.size());
            for (AppPeerStatus peer : peers) {
                rewritten.add(peer != null ? peer.forRequest(requestScheme, requestHost) : null);
            }
            return new InteropTopology(selfAppId, harnessMcpAvailable, List.copyOf(rewritten), routes);
        }
    }

    public record AppLaunchResult(
            boolean ok,
            boolean started,
            String appId,
            String url,
            Map<String, String> deepLinks,
            String error
    ) {
        public static AppLaunchResult running(KompileAppId app, String url, boolean started) {
            String normalized = WebHarnessLauncher.normalizeBaseUrl(url);
            return new AppLaunchResult(
                    true,
                    started,
                    app.id(),
                    normalized != null ? normalized : "",
                    app.resolveDeepLinks(normalized),
                    null
            );
        }

        public static AppLaunchResult failure(String appId, String error) {
            return new AppLaunchResult(false, false, appId != null ? appId : "", "", Map.of(), error);
        }

        /** Returns a copy whose loopback URLs follow the incoming request's scheme and host. */
        public AppLaunchResult forRequest(String requestScheme, String requestHost) {
            if (requestHost == null || requestHost.isBlank() || !ok) {
                return this;
            }
            String rewrittenUrl = WebHarnessLauncher.rewriteLoopbackUrlForRequest(url, requestScheme, requestHost);
            Map<String, String> rewrittenLinks = rewriteDeepLinks(deepLinks, requestScheme, requestHost);
            return new AppLaunchResult(ok, started, appId, rewrittenUrl, rewrittenLinks, error);
        }
    }

    private static Map<String, String> rewriteDeepLinks(
            Map<String, String> deepLinks,
            String requestScheme,
            String requestHost) {
        if (deepLinks == null || deepLinks.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>(deepLinks.size());
        for (Map.Entry<String, String> entry : deepLinks.entrySet()) {
            out.put(entry.getKey(),
                    WebHarnessLauncher.rewriteLoopbackUrlForRequest(entry.getValue(), requestScheme, requestHost));
        }
        return Map.copyOf(out);
    }

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;
    private final Supplier<String> chatUrlSupplier;
    private final BooleanSupplier chatInstalledSupplier;
    private final BooleanSupplier mcpAvailableSupplier;
    private final BooleanSupplier stagingInstalledSupplier;
    private final Supplier<String> stagingUrlSupplier;

    public AppInteropRegistry() {
        this(
                CompanionModuleDetector::detect,
                WebHarnessLauncher::discoverLiveUrl,
                WebHarnessLauncher::isInstalled,
                () -> HarnessMcpClient.resolveKompileBinary() != null,
                AppInteropRegistry::isModelStagingInstalled,
                AppInteropRegistry::discoverLiveModelStagingUrl
        );
    }

    public AppInteropRegistry(
            Supplier<CompanionModuleDetector.Status> moduleDetector,
            Supplier<String> chatUrlSupplier,
            BooleanSupplier chatInstalledSupplier,
            BooleanSupplier mcpAvailableSupplier) {
        this(
                moduleDetector,
                chatUrlSupplier,
                chatInstalledSupplier,
                mcpAvailableSupplier,
                () -> false,
                () -> null
        );
    }

    public AppInteropRegistry(
            Supplier<CompanionModuleDetector.Status> moduleDetector,
            Supplier<String> chatUrlSupplier,
            BooleanSupplier chatInstalledSupplier,
            BooleanSupplier mcpAvailableSupplier,
            BooleanSupplier stagingInstalledSupplier,
            Supplier<String> stagingUrlSupplier) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
        this.chatUrlSupplier = chatUrlSupplier != null ? chatUrlSupplier : WebHarnessLauncher::discoverLiveUrl;
        this.chatInstalledSupplier = chatInstalledSupplier != null ? chatInstalledSupplier : WebHarnessLauncher::isInstalled;
        this.mcpAvailableSupplier = mcpAvailableSupplier != null
                ? mcpAvailableSupplier
                : () -> HarnessMcpClient.resolveKompileBinary() != null;
        this.stagingInstalledSupplier = stagingInstalledSupplier != null
                ? stagingInstalledSupplier
                : AppInteropRegistry::isModelStagingInstalled;
        this.stagingUrlSupplier = stagingUrlSupplier != null
                ? stagingUrlSupplier
                : AppInteropRegistry::discoverLiveModelStagingUrl;
    }

    /**
     * Discovers the full cross-application topology relative to {@code self}.
     */
    public InteropTopology discoverTopology(KompileAppId self) {
        CompanionModuleDetector.Status status = safeDetect();
        String chatUrl = WebHarnessLauncher.normalizeBaseUrl(safeChatUrl());
        boolean chatInstalled = chatUrl != null || safeBool(chatInstalledSupplier);
        boolean mcpAvailable = safeBool(mcpAvailableSupplier);

        List<AppPeerStatus> peers = new ArrayList<>();
        peers.add(buildChatPeer(self == KompileAppId.CHAT_HARNESS, chatInstalled, chatUrl));
        peers.add(buildCompanionPeer(
                KompileAppId.CONTEXTUAL_INTELLIGENCE,
                self == KompileAppId.CONTEXTUAL_INTELLIGENCE,
                status != null && status.contextualIntelligenceInstalled(),
                status != null && status.contextualIntelligenceRunning(),
                status != null ? status.activeContextualIntelligenceUrl() : null,
                status != null && status.contextualIntelligenceSource() != null
                        ? status.contextualIntelligenceSource().name() : "NONE"
        ));
        peers.add(buildCompanionPeer(
                KompileAppId.CODING_TOOLS,
                self == KompileAppId.CODING_TOOLS,
                status != null && status.codingToolsInstalled(),
                status != null && status.codingToolsRunning(),
                status != null ? status.activeCodingToolsUrl() : null,
                status != null && status.codingToolsSource() != null
                        ? status.codingToolsSource().name() : "NONE"
        ));
        peers.add(buildCompanionPeer(
                KompileAppId.KOURIER,
                self == KompileAppId.KOURIER,
                status != null && status.kourierInstalled(),
                status != null && status.kourierRunning(),
                status != null ? status.activeKourierUrl() : null,
                status != null && status.kourierSource() != null
                        ? status.kourierSource().name() : "NONE"
        ));
        peers.add(buildCompanionPeer(
                KompileAppId.CRAWL_MANAGER,
                self == KompileAppId.CRAWL_MANAGER,
                status != null && status.crawlManagerInstalled(),
                status != null && status.crawlManagerRunning(),
                status != null ? status.activeCrawlManagerUrl() : null,
                status != null && status.crawlManagerSource() != null
                        ? status.crawlManagerSource().name() : "NONE"
        ));
        String stagingUrl = WebHarnessLauncher.normalizeBaseUrl(safeSupplier(stagingUrlSupplier));
        boolean stagingRunning = stagingUrl != null && !stagingUrl.isBlank();
        boolean stagingInstalled = stagingRunning || safeBool(stagingInstalledSupplier);
        peers.add(buildCompanionPeer(
                KompileAppId.MODEL_STAGING,
                self == KompileAppId.MODEL_STAGING,
                stagingInstalled,
                stagingRunning,
                stagingUrl,
                stagingRunning ? "LOCAL_PROBE" : "NONE"
        ));

        Map<String, String> routes = new LinkedHashMap<>();
        if (status != null) {
            if (self != KompileAppId.CONTEXTUAL_INTELLIGENCE) {
                routes.putAll(status.contextualIntelligenceRoutes());
            }
            if (self != KompileAppId.CODING_TOOLS) {
                routes.putAll(status.codingToolsRoutes());
            }
            if (self != KompileAppId.KOURIER) {
                routes.putAll(status.kourierRoutes());
            }
            if (self != KompileAppId.CRAWL_MANAGER) {
                routes.putAll(status.crawlManagerRoutes());
            }
        }

        return new InteropTopology(
                self != null ? self.id() : "unknown",
                mcpAvailable,
                List.copyOf(peers),
                Map.copyOf(routes)
        );
    }

    /**
     * Discovers live status for a single target application relative to {@code self}.
     */
    public AppPeerStatus discoverPeer(KompileAppId self, KompileAppId target) {
        if (target == null) {
            return null;
        }
        return discoverTopology(self).peer(target);
    }

    /**
     * Idempotently ensures {@code target} is running. Returns immediately if already live;
     * otherwise spawns the installed launcher and waits up to {@code timeout} for readiness.
     */
    public AppLaunchResult launch(KompileAppId target, Duration timeout) {
        if (target == null) {
            return AppLaunchResult.failure("", "Target application ID is required.");
        }
        Duration effectiveTimeout = timeout != null && !timeout.isNegative() && !timeout.isZero()
                ? timeout
                : DEFAULT_LAUNCH_TIMEOUT;

        return switch (target) {
            case CHAT_HARNESS -> {
                WebHarnessLauncher.LaunchResult res = WebHarnessLauncher.launchIfNeeded(effectiveTimeout);
                yield res.ok()
                        ? AppLaunchResult.running(KompileAppId.CHAT_HARNESS, res.chatUrl(), res.started())
                        : AppLaunchResult.failure(KompileAppId.CHAT_HARNESS.id(), res.error());
            }
            case CONTEXTUAL_INTELLIGENCE, CODING_TOOLS, KOURIER -> {
                WebHarnessLauncher.CompanionLaunchResult res =
                        WebHarnessLauncher.launchCompanionIfNeeded(target.id(), effectiveTimeout);
                yield res.ok()
                        ? AppLaunchResult.running(target, res.url(), res.started())
                        : AppLaunchResult.failure(target.id(), res.error());
            }
            case CRAWL_MANAGER -> launchCrawlManagerIfNeeded(effectiveTimeout);
            case MODEL_STAGING -> launchModelStagingIfNeeded(effectiveTimeout);
        };
    }

    /**
     * Populates backward-compatible {@code /api/config} interop fields from a unified
     * {@link InteropTopology}, keeping legacy SPA callers working seamlessly.
     */
    public static Map<String, Object> buildConfigInteropFields(InteropTopology topology) {
        Map<String, Object> out = new LinkedHashMap<>();
        AppPeerStatus chat = topology.peer(KompileAppId.CHAT_HARNESS);
        AppPeerStatus ci = topology.peer(KompileAppId.CONTEXTUAL_INTELLIGENCE);
        AppPeerStatus ct = topology.peer(KompileAppId.CODING_TOOLS);
        AppPeerStatus kourier = topology.peer(KompileAppId.KOURIER);
        AppPeerStatus crawl = topology.peer(KompileAppId.CRAWL_MANAGER);
        AppPeerStatus staging = topology.peer(KompileAppId.MODEL_STAGING);

        boolean chatRunning = chat != null && chat.running();
        String chatUrl = chatRunning ? chat.url() : "";
        out.put("chatHarnessInstalled", chat != null && chat.installed());
        out.put("chatRunning", chatRunning);
        out.put("chatUrl", chatUrl);
        out.put("chatSettingsUrl", chatRunning ? chat.deepLinks().getOrDefault("settings", chatUrl + "/#/settings") : "");
        out.put("chatSourcesUrl", chatRunning ? chat.deepLinks().getOrDefault("sources", chatUrl + "/#/sources") : "");

        out.put("contextualIntelligenceInstalled", ci != null && ci.installed());
        out.put("contextualIntelligenceRunning", ci != null && ci.running());
        out.put("contextualIntelligenceUrl", ci != null && ci.running() ? ci.url() : "");

        out.put("codingToolsInstalled", ct != null && ct.installed());
        out.put("codingToolsRunning", ct != null && ct.running());
        out.put("codingToolsUrl", ct != null && ct.running() ? ct.url() : "");

        out.put("kourierInstalled", kourier != null && kourier.installed());
        out.put("kourierRunning", kourier != null && kourier.running());
        out.put("kourierUrl", kourier != null && kourier.running() ? kourier.url() : "");

        out.put("crawlManagerInstalled", crawl != null && crawl.installed());
        out.put("crawlManagerRunning", crawl != null && crawl.running());
        out.put("crawlUrl", crawl != null && crawl.running() ? crawl.url() : "");

        out.put("modelStagingInstalled", staging != null && staging.installed());
        out.put("modelStagingRunning", staging != null && staging.running());
        out.put("modelStagingUrl", staging != null && staging.running() ? staging.url() : "");

        out.put("harnessMcpAvailable", topology.harnessMcpAvailable());
        out.put("interopPeers", topology.peers());
        return out;
    }

    /**
     * Populates backward-compatible {@code /api/service-endpoints} payload from an
     * {@link InteropTopology}.
     */
    public static Map<String, Object> buildServiceEndpointsPayload(InteropTopology topology) {
        AppPeerStatus chat = topology.peer(KompileAppId.CHAT_HARNESS);
        AppPeerStatus ci = topology.peer(KompileAppId.CONTEXTUAL_INTELLIGENCE);
        AppPeerStatus ct = topology.peer(KompileAppId.CODING_TOOLS);
        AppPeerStatus kourier = topology.peer(KompileAppId.KOURIER);
        AppPeerStatus crawl = topology.peer(KompileAppId.CRAWL_MANAGER);
        AppPeerStatus staging = topology.peer(KompileAppId.MODEL_STAGING);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("adminUrl", "");
        body.put("chatUrl", chat != null && !chat.self() && chat.running() ? chat.url() : "");
        body.put("crawlUrl", crawl != null && !crawl.self() && crawl.running() ? crawl.url() : "");
        body.put("contextualIntelligenceUrl", ci != null && !ci.self() && ci.running() ? ci.url() : "");
        body.put("codingToolsUrl", ct != null && !ct.self() && ct.running() ? ct.url() : "");
        body.put("kourierUrl", kourier != null && !kourier.self() && kourier.running() ? kourier.url() : "");
        body.put("stagingUrl", staging != null && !staging.self() && staging.running() ? staging.url() : "");
        body.put("servingUrl", "");
        body.put("routes", topology.routes());
        return body;
    }

    private static AppPeerStatus buildChatPeer(boolean self, boolean installed, String chatUrl) {
        boolean running = self || (chatUrl != null && !chatUrl.isBlank());
        String effectiveUrl = self ? "" : (chatUrl != null ? chatUrl : "");
        boolean effectiveInstalled = self || installed;
        boolean launchable = !self && !running && effectiveInstalled;
        String hint = running
                ? ""
                : (effectiveInstalled ? KompileAppId.CHAT_HARNESS.launchCommand() : KompileAppId.CHAT_HARNESS.installCommand());
        return new AppPeerStatus(
                KompileAppId.CHAT_HARNESS.id(),
                KompileAppId.CHAT_HARNESS.displayName(),
                KompileAppId.CHAT_HARNESS.shortLabel(),
                KompileAppId.CHAT_HARNESS.icon(),
                effectiveInstalled,
                running,
                self,
                launchable,
                effectiveUrl,
                self ? "SELF" : (running ? "INSTANCE_REGISTRY" : "NONE"),
                KompileAppId.CHAT_HARNESS.resolveDeepLinks(effectiveUrl),
                hint
        );
    }

    private static AppPeerStatus buildCompanionPeer(
            KompileAppId app,
            boolean self,
            boolean installed,
            boolean running,
            String activeUrl,
            String source) {
        boolean effectiveInstalled = self || installed;
        boolean effectiveRunning = self || running;
        String normalizedUrl = self ? "" : (effectiveRunning ? WebHarnessLauncher.normalizeBaseUrl(activeUrl) : "");
        if (normalizedUrl == null) {
            normalizedUrl = "";
        }
        boolean launchable = !self && !effectiveRunning && effectiveInstalled;
        String hint = effectiveRunning
                ? ""
                : (effectiveInstalled ? app.launchCommand() : app.installCommand());
        return new AppPeerStatus(
                app.id(),
                app.displayName(),
                app.shortLabel(),
                app.icon(),
                effectiveInstalled,
                effectiveRunning,
                self,
                launchable,
                normalizedUrl,
                self ? "SELF" : source,
                app.resolveDeepLinks(normalizedUrl),
                hint
        );
    }

    private static AppLaunchResult launchCrawlManagerIfNeeded(Duration timeout) {
        synchronized (CRAWL_LAUNCH_LOCK) {
            CompanionModuleDetector.Status current = CompanionModuleDetector.detect();
            String existing = WebHarnessLauncher.normalizeBaseUrl(current.activeCrawlManagerUrl());
            if (existing != null) {
                return AppLaunchResult.running(KompileAppId.CRAWL_MANAGER, existing, false);
            }
            Path kompileHome = KompileHome.homeDirectory().toPath();
            Path wrapper = kompileHome.resolve("bin").resolve(KompileAppId.CRAWL_MANAGER.binName()).toAbsolutePath().normalize();
            Path jar = kompileHome.resolve("lib").resolve(KompileAppId.CRAWL_MANAGER.jarName()).toAbsolutePath().normalize();
            List<String> cmd = new ArrayList<>();
            if (Files.isExecutable(wrapper)) {
                cmd.add(wrapper.toString());
            } else if (Files.isRegularFile(jar)) {
                cmd.add(resolveJavaBinary());
                cmd.add("-jar");
                cmd.add(jar.toString());
            } else {
                return AppLaunchResult.failure(
                        KompileAppId.CRAWL_MANAGER.id(),
                        "Crawl Manager is not installed. Run '" + KompileAppId.CRAWL_MANAGER.installCommand() + "'.");
            }
            Path logDir = kompileHome.resolve("logs");
            Path logFile = logDir.resolve("crawl-manager-launch.log");
            try {
                Files.createDirectories(logDir);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
                Process proc = pb.start();

                long deadline = System.currentTimeMillis() + timeout.toMillis();
                while (System.currentTimeMillis() < deadline) {
                    String live = WebHarnessLauncher.normalizeBaseUrl(CompanionModuleDetector.detect().activeCrawlManagerUrl());
                    if (live != null) {
                        return AppLaunchResult.running(KompileAppId.CRAWL_MANAGER, live, true);
                    }
                    if (!proc.isAlive()) {
                        String tail = readLogTail(logFile);
                        return AppLaunchResult.failure(
                                KompileAppId.CRAWL_MANAGER.id(),
                                "Crawl Manager exited (code " + proc.exitValue() + ")"
                                        + (tail.isBlank() ? "" : ": " + tail));
                    }
                    try {
                        Thread.sleep(POLL_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return AppLaunchResult.failure(KompileAppId.CRAWL_MANAGER.id(),
                                "Interrupted while waiting for Crawl Manager to start");
                    }
                }
                String last = WebHarnessLauncher.normalizeBaseUrl(CompanionModuleDetector.detect().activeCrawlManagerUrl());
                if (last != null) {
                    return AppLaunchResult.running(KompileAppId.CRAWL_MANAGER, last, true);
                }
                String tail = readLogTail(logFile);
                return AppLaunchResult.failure(
                        KompileAppId.CRAWL_MANAGER.id(),
                        "Timed out waiting for Crawl Manager to start" + (tail.isBlank() ? "" : " (" + tail + ")"));
            } catch (IOException e) {
                return AppLaunchResult.failure(KompileAppId.CRAWL_MANAGER.id(),
                        "Failed to launch Crawl Manager: " + e.getMessage());
            }
        }
    }

    public static boolean isModelStagingInstalled() {
        return isModelStagingInstalled(KompileHome.homeDirectory().toPath());
    }

    static boolean isModelStagingInstalled(Path kompileHome) {
        if (kompileHome == null) {
            return false;
        }
        Path bin = kompileHome.resolve("bin");
        Path lib = kompileHome.resolve("lib");
        if (Files.isExecutable(bin.resolve(KompileAppId.MODEL_STAGING.binName()))
                || Files.isExecutable(bin.resolve(KompileAppId.MODEL_STAGING.binName() + ".sh"))
                || Files.isRegularFile(lib.resolve(KompileAppId.MODEL_STAGING.jarName()))) {
            return true;
        }
        Path compDir = kompileHome.resolve("components").resolve("kompile-model-staging");
        if (Files.isDirectory(compDir)) {
            try (Stream<Path> walk = Files.walk(compDir, 3)) {
                return walk.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"));
            } catch (IOException ignored) {
                return false;
            }
        }
        return false;
    }

    public static String discoverLiveModelStagingUrl() {
        String prop = System.getProperty(MODEL_STAGING_URL_PROPERTY);
        if (prop != null && !prop.isBlank()) {
            return WebHarnessLauncher.normalizeBaseUrl(prop);
        }
        String env = System.getenv(MODEL_STAGING_URL_ENV);
        if (env != null && !env.isBlank()) {
            return WebHarnessLauncher.normalizeBaseUrl(env);
        }
        String registered = discoverRegisteredModelStagingUrl(KompileHome.homeDirectory().toPath());
        if (registered != null) {
            return registered;
        }
        return probeDefaultModelStagingCached()
                ? "http://localhost:" + KompileAppId.MODEL_STAGING.defaultPort()
                : null;
    }

    private static String discoverRegisteredModelStagingUrl(Path kompileHome) {
        if (kompileHome == null) {
            return null;
        }
        try {
            for (InstanceInfo info : InstanceRegistry.listLive(kompileHome)) {
                if (info == null || info.getPort() <= 0) {
                    continue;
                }
                String type = info.getType() != null ? info.getType().toLowerCase(Locale.ROOT) : "";
                String name = info.getName() != null ? info.getName().toLowerCase(Locale.ROOT) : "";
                if ("staging".equals(type) || "model-staging".equals(type) || name.contains("model-staging")) {
                    return WebHarnessLauncher.normalizeBaseUrl(info.getUrl());
                }
            }
        } catch (Exception ignored) {
            // Fall through to local port probe
        }
        return null;
    }

    private static boolean probeDefaultModelStagingCached() {
        long now = System.currentTimeMillis();
        if (now - lastStagingProbeAtMs < STAGING_PROBE_CACHE_MS) {
            return lastStagingProbeOk;
        }
        boolean ok = probeHttp200("http://127.0.0.1:" + KompileAppId.MODEL_STAGING.defaultPort() + "/actuator/health");
        lastStagingProbeOk = ok;
        lastStagingProbeAtMs = now;
        return ok;
    }

    private static boolean probeHttp200(String url) {
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(400);
            conn.setReadTimeout(600);
            int status = conn.getResponseCode();
            conn.disconnect();
            return status >= 200 && status < 300;
        } catch (Exception ignored) {
            return false;
        }
    }

    static List<String> buildModelStagingCommand(Path kompileHome) {
        if (kompileHome == null) {
            return null;
        }
        Path bin = kompileHome.resolve("bin");
        Path wrapper = bin.resolve(KompileAppId.MODEL_STAGING.binName()).toAbsolutePath().normalize();
        Path script = bin.resolve(KompileAppId.MODEL_STAGING.binName() + ".sh").toAbsolutePath().normalize();
        Path jar = kompileHome.resolve("lib").resolve(KompileAppId.MODEL_STAGING.jarName()).toAbsolutePath().normalize();

        List<String> cmd = new ArrayList<>();
        if (Files.isExecutable(wrapper)) {
            cmd.add(wrapper.toString());
        } else if (Files.isExecutable(script)) {
            cmd.add(script.toString());
        } else if (Files.isRegularFile(jar)) {
            cmd.add(resolveJavaBinary());
            cmd.add("-jar");
            cmd.add(jar.toString());
            cmd.add("--server.port=" + KompileAppId.MODEL_STAGING.defaultPort());
        } else {
            return null;
        }
        return cmd;
    }

    private static AppLaunchResult launchModelStagingIfNeeded(Duration timeout) {
        synchronized (STAGING_LAUNCH_LOCK) {
            lastStagingProbeAtMs = 0L;
            String existing = discoverLiveModelStagingUrl();
            if (existing != null) {
                return AppLaunchResult.running(KompileAppId.MODEL_STAGING, existing, false);
            }
            Path kompileHome = KompileHome.homeDirectory().toPath();
            List<String> cmd = buildModelStagingCommand(kompileHome);
            if (cmd == null || cmd.isEmpty()) {
                return AppLaunchResult.failure(
                        KompileAppId.MODEL_STAGING.id(),
                        "Model Staging is not installed. Run '" + KompileAppId.MODEL_STAGING.installCommand() + "'.");
            }
            Path logDir = kompileHome.resolve("logs");
            Path logFile = logDir.resolve("model-staging-launch.log");
            try {
                Files.createDirectories(logDir);
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()));
                Process proc = pb.start();

                long deadline = System.currentTimeMillis() + timeout.toMillis();
                while (System.currentTimeMillis() < deadline) {
                    lastStagingProbeAtMs = 0L;
                    String live = discoverLiveModelStagingUrl();
                    if (live != null) {
                        return AppLaunchResult.running(KompileAppId.MODEL_STAGING, live, true);
                    }
                    if (!proc.isAlive()) {
                        String tail = readLogTail(logFile);
                        return AppLaunchResult.failure(
                                KompileAppId.MODEL_STAGING.id(),
                                "Model Staging exited (code " + proc.exitValue() + ")"
                                        + (tail.isBlank() ? "" : ": " + tail));
                    }
                    try {
                        Thread.sleep(POLL_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return AppLaunchResult.failure(KompileAppId.MODEL_STAGING.id(),
                                "Interrupted while waiting for Model Staging to start");
                    }
                }
                lastStagingProbeAtMs = 0L;
                String last = discoverLiveModelStagingUrl();
                if (last != null) {
                    return AppLaunchResult.running(KompileAppId.MODEL_STAGING, last, true);
                }
                String tail = readLogTail(logFile);
                return AppLaunchResult.failure(
                        KompileAppId.MODEL_STAGING.id(),
                        "Timed out waiting for Model Staging to start" + (tail.isBlank() ? "" : " (" + tail + ")"));
            } catch (IOException e) {
                return AppLaunchResult.failure(KompileAppId.MODEL_STAGING.id(),
                        "Failed to launch Model Staging: " + e.getMessage());
            }
        }
    }

    private static String safeSupplier(Supplier<String> supplier) {
        try {
            return supplier != null ? supplier.get() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String resolveJavaBinary() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            Path candidate = Path.of(javaHome, "bin", "java");
            if (Files.isExecutable(candidate)) {
                return candidate.toString();
            }
        }
        return "java";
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

    private CompanionModuleDetector.Status safeDetect() {
        try {
            return moduleDetector.get();
        } catch (Exception ignored) {
            return null;
        }
    }

    private String safeChatUrl() {
        try {
            return chatUrlSupplier.get();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean safeBool(BooleanSupplier supplier) {
        try {
            return supplier != null && supplier.getAsBoolean();
        } catch (Exception ignored) {
            return false;
        }
    }
}
