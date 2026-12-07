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
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Lightweight, zero-ML detector for installed and running Kompile companion modules
 * (currently {@code contextual-intelligence} and {@code local-runtime}).
 *
 * <p>Shared by {@code kompile-cli-main} (CLI chat, headless harness, MCP stdio) and
 * {@code kompile-app-chat-harness} (slim web harness) so both surfaces agree on module
 * availability without pulling ND4J, Hibernate, or graph-reasoning classes onto the
 * slim harness classpath.</p>
 */
public final class CompanionModuleDetector {

    public static final String CONTEXTUAL_INTELLIGENCE_MODULE = "contextual-intelligence";
    public static final String LOCAL_RUNTIME_MODULE = "local-runtime";

    public static final String CONTEXTUAL_INTELLIGENCE_COMPONENT_ID = "kompile-app-contextual-intelligence";
    public static final String CONTEXTUAL_INTELLIGENCE_JAR = "kompile-contextual-intelligence.jar";
    public static final String CONTEXTUAL_INTELLIGENCE_INFO_FILE = ".contextual-intelligence-info.json";
    public static final String CONTEXTUAL_INTELLIGENCE_URL_CONFIG_KEY = "contextualIntelligenceUrl";

    public static final String LOCAL_RUNTIME_JAR = "kompile-local-runtime.jar";
    public static final String LOCAL_RUNTIME_INFO_FILE = ".local-runtime-info.json";
    public static final String LOCAL_RUNTIME_SENTINEL_RESOURCE =
            "ai/kompile/graph/reasoning/unified/UnifiedGraph.class";

    public static final int CONTEXTUAL_INTELLIGENCE_DEFAULT_PORT = 8083;
    public static final String CONTEXTUAL_INTELLIGENCE_DEFAULT_URL =
            "http://localhost:" + CONTEXTUAL_INTELLIGENCE_DEFAULT_PORT;
    public static final String CONTEXTUAL_INTELLIGENCE_URL_PROPERTY = "kompile.contextual-intelligence.url";
    public static final String CONTEXTUAL_INTELLIGENCE_URL_ENV = "KOMPILE_CONTEXTUAL_INTELLIGENCE_URL";
    public static final String CONTEXTUAL_INTELLIGENCE_PROBE_PROPERTY = "kompile.contextual-intelligence.probe";

    /**
     * API path prefixes served by {@code kompile-app-contextual-intelligence} that the slim
     * chat harness routes to it when running. Kept aligned with
     * {@code service-endpoint-routing.ts}.
     */
    public static final List<String> CONTEXTUAL_INTELLIGENCE_ROUTE_PREFIXES = List.of(
            "/api/graph",
            "/api/graph-eval",
            "/api/graph-ontology",
            "/api/graph-sim",
            "/api/kb-config",
            "/api/kb/verify",
            "/api/kb/weights",
            "/api/process/ontology",
            "/api/explain",
            "/api/grounding",
            "/api/kb-grounding",
            "/api/knowledge-graph",
            "/api/fact-sheets"
    );

    private static final long PROBE_CACHE_TTL_MS = 5_000L;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 200;
    private static final int PROBE_READ_TIMEOUT_MS = 250;

    private static volatile long lastProbeAtMs = 0L;
    private static volatile boolean lastProbeReachable = false;

    private CompanionModuleDetector() {
    }

    public enum Source {
        SYSTEM_PROPERTY,
        ENVIRONMENT,
        MANAGED_CONFIG,
        MANAGED_INSTANCE,
        LOCAL_PROBE,
        NONE
    }

    public record Status(
            boolean contextualIntelligenceInstalled,
            boolean contextualIntelligenceRunning,
            String contextualIntelligenceUrl,
            Source contextualIntelligenceSource,
            boolean localRuntimeInstalled) {

        /** Active URL when Contextual Intelligence is running/configured, else {@code null}. */
        public String activeContextualIntelligenceUrl() {
            return contextualIntelligenceRunning && contextualIntelligenceUrl != null
                    && !contextualIntelligenceUrl.isBlank()
                    ? contextualIntelligenceUrl
                    : null;
        }

        /** Summary map of companion modules detected on disk or classpath. */
        public Map<String, Boolean> installedModules() {
            Map<String, Boolean> modules = new LinkedHashMap<>();
            modules.put(CONTEXTUAL_INTELLIGENCE_MODULE, contextualIntelligenceInstalled);
            modules.put(LOCAL_RUNTIME_MODULE, localRuntimeInstalled);
            return Map.copyOf(modules);
        }

        /**
         * Prefix-to-persona route table for {@code /api/service-endpoints} when Contextual
         * Intelligence is running, or an empty map when stopped.
         */
        public Map<String, String> contextualIntelligenceRoutes() {
            if (!contextualIntelligenceRunning || activeContextualIntelligenceUrl() == null) {
                return Map.of();
            }
            Map<String, String> routes = new LinkedHashMap<>();
            for (String prefix : CONTEXTUAL_INTELLIGENCE_ROUTE_PREFIXES) {
                routes.put(prefix, CONTEXTUAL_INTELLIGENCE_MODULE);
            }
            return Map.copyOf(routes);
        }
    }

    /** Detect companion modules using the current runtime environment, install roots, and registry. */
    public static Status detect() {
        List<Path> roots = candidateInstallRoots();
        boolean ciInstalled = isContextualIntelligenceInstalled(roots);
        boolean lrInstalled = isLocalRuntimeInstalled(roots, isLocalRuntimeOnClasspath());
        return detect(
                ciInstalled,
                lrInstalled,
                System.getProperty(CONTEXTUAL_INTELLIGENCE_URL_PROPERTY),
                System.getenv(CONTEXTUAL_INTELLIGENCE_URL_ENV),
                readConfiguredContextualIntelligenceUrl(),
                discoverRegisteredContextualIntelligenceUrl(),
                isProbeEnabled() ? CompanionModuleDetector::probeDefaultLocalPortCached : () -> false);
    }

    /** Deterministic seam for unit tests — performs no filesystem/registry/network I/O. */
    public static Status detect(
            boolean contextualIntelligenceInstalled,
            boolean localRuntimeInstalled,
            String propertyUrl,
            String envUrl,
            String managedConfigUrl,
            String registeredInstanceUrl,
            BooleanSupplier localPortProbe) {
        String url = normalizeUrl(propertyUrl);
        if (url != null) {
            return new Status(contextualIntelligenceInstalled, true, url, Source.SYSTEM_PROPERTY, localRuntimeInstalled);
        }
        url = normalizeUrl(envUrl);
        if (url != null) {
            return new Status(contextualIntelligenceInstalled, true, url, Source.ENVIRONMENT, localRuntimeInstalled);
        }
        url = normalizeUrl(managedConfigUrl);
        if (url != null) {
            return new Status(contextualIntelligenceInstalled, true, url, Source.MANAGED_CONFIG, localRuntimeInstalled);
        }
        url = normalizeUrl(registeredInstanceUrl);
        if (url != null) {
            return new Status(contextualIntelligenceInstalled, true, url, Source.MANAGED_INSTANCE, localRuntimeInstalled);
        }
        if (contextualIntelligenceInstalled && localPortProbe != null && localPortProbe.getAsBoolean()) {
            return new Status(true, true, CONTEXTUAL_INTELLIGENCE_DEFAULT_URL, Source.LOCAL_PROBE, localRuntimeInstalled);
        }
        return new Status(contextualIntelligenceInstalled, false, null, Source.NONE, localRuntimeInstalled);
    }

    /** Check whether Contextual Intelligence artifacts exist under any of the given install roots. */
    public static boolean isContextualIntelligenceInstalled(List<Path> installRoots) {
        if (installRoots == null) {
            return false;
        }
        for (Path root : installRoots) {
            if (root == null) {
                continue;
            }
            if (Files.isRegularFile(root.resolve("lib").resolve(CONTEXTUAL_INTELLIGENCE_JAR))
                    || Files.isRegularFile(root.resolve(CONTEXTUAL_INTELLIGENCE_JAR))
                    || Files.isRegularFile(root.resolve(CONTEXTUAL_INTELLIGENCE_INFO_FILE))) {
                return true;
            }
            Path componentDir = root.resolve("components").resolve(CONTEXTUAL_INTELLIGENCE_COMPONENT_ID);
            if (containsJar(componentDir)) {
                return true;
            }
        }
        return false;
    }

    /** Check whether Local Runtime artifacts exist under any install root or on the classpath. */
    public static boolean isLocalRuntimeInstalled(List<Path> installRoots, boolean onClasspath) {
        if (onClasspath) {
            return true;
        }
        if (installRoots == null) {
            return false;
        }
        for (Path root : installRoots) {
            if (root == null) {
                continue;
            }
            if (Files.isRegularFile(root.resolve("lib").resolve(LOCAL_RUNTIME_JAR))
                    || Files.isRegularFile(root.resolve(LOCAL_RUNTIME_JAR))
                    || Files.isRegularFile(root.resolve(LOCAL_RUNTIME_INFO_FILE))) {
                return true;
            }
        }
        return false;
    }

    /** Passive classpath probe (never initializes ND4J or graph-reasoning classes). */
    public static boolean isLocalRuntimeOnClasspath() {
        ClassLoader cl = CompanionModuleDetector.class.getClassLoader();
        return cl != null && cl.getResource(LOCAL_RUNTIME_SENTINEL_RESOURCE) != null;
    }

    /** Clear cached loopback probe result (for tests or right after starting/stopping a process). */
    public static void clearProbeCache() {
        lastProbeAtMs = 0L;
        lastProbeReachable = false;
    }

    /**
     * Resolve the Contextual Intelligence base URL for CLI/MCP tool wiring.
     *
     * <p>An explicit {@code appBaseUrl} ({@code --url}) wins outright and disables companion
     * auto-routing. When {@code localRuntimePresent} is false (slim harness), any running
     * Contextual Intelligence instance (property, env, managed config, live registry, or local
     * probe) is returned so pure-JDK HTTP graph/reasoning tools activate automatically. When
     * {@code localRuntimePresent} is true, project-local graph storage stays authoritative unless
     * Contextual Intelligence was explicitly configured via property, env, or managed config.</p>
     */
    public static String resolveContextualIntelligenceForCli(
            String appBaseUrl, boolean localRuntimePresent, Status status) {
        if (appBaseUrl != null && !appBaseUrl.isBlank()) {
            return null;
        }
        if (status == null || !status.contextualIntelligenceRunning()) {
            return null;
        }
        if (localRuntimePresent) {
            boolean explicit = switch (status.contextualIntelligenceSource()) {
                case SYSTEM_PROPERTY, ENVIRONMENT, MANAGED_CONFIG -> true;
                case MANAGED_INSTANCE, LOCAL_PROBE, NONE -> false;
            };
            return explicit ? status.activeContextualIntelligenceUrl() : null;
        }
        return status.activeContextualIntelligenceUrl();
    }

    static List<Path> candidateInstallRoots() {
        Set<Path> roots = new LinkedHashSet<>();
        addPath(roots, System.getProperty("kompile.dist.home"));
        addPath(roots, System.getenv("KOMPILE_DIST_HOME"));
        addPath(roots, System.getProperty("kompile.install.dir"));
        addPath(roots, System.getenv("KOMPILE_INSTALL_DIR"));
        try {
            var source = CompanionModuleDetector.class.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                Path loc = Path.of(source.getLocation().toURI()).toAbsolutePath().normalize();
                Path parent = Files.isRegularFile(loc) ? loc.getParent() : loc;
                if (parent != null) {
                    if ("lib".equals(parent.getFileName() != null ? parent.getFileName().toString() : "")) {
                        Path grandParent = parent.getParent();
                        if (grandParent != null) {
                            roots.add(grandParent);
                        }
                    } else {
                        roots.add(parent);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
            roots.add(home.resolve("dist"));
            roots.add(home);
        } catch (Exception ignored) {
        }
        return new ArrayList<>(roots);
    }

    private static void addPath(Set<Path> roots, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            roots.add(Path.of(raw.trim()).toAbsolutePath().normalize());
        } catch (Exception ignored) {
        }
    }

    private static boolean containsJar(Path componentDir) {
        if (componentDir == null || !Files.isDirectory(componentDir)) {
            return false;
        }
        try (Stream<Path> walk = Files.walk(componentDir, 2)) {
            return walk.anyMatch(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".jar"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String readConfiguredContextualIntelligenceUrl() {
        try {
            Path configPath = KompileHome.configDirectory().toPath().resolve(ServiceEndpointsConfigManager.FILENAME);
            if (!Files.isRegularFile(configPath)) {
                return null;
            }
            JsonNode root = JsonUtils.standardMapper().readTree(configPath.toFile());
            JsonNode node = root.get(CONTEXTUAL_INTELLIGENCE_URL_CONFIG_KEY);
            return node != null && node.isTextual() ? normalizeUrl(node.asText()) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String discoverRegisteredContextualIntelligenceUrl() {
        try {
            InstanceInfo info = InstanceRegistry.findByType(CONTEXTUAL_INTELLIGENCE_COMPONENT_ID);
            if (info == null) {
                info = InstanceRegistry.findByType(CONTEXTUAL_INTELLIGENCE_MODULE);
            }
            return info != null ? normalizeUrl(info.getUrl()) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isProbeEnabled() {
        String raw = System.getProperty(CONTEXTUAL_INTELLIGENCE_PROBE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return true;
        }
        return !"false".equalsIgnoreCase(raw.trim()) && !"0".equals(raw.trim());
    }

    private static boolean probeDefaultLocalPortCached() {
        long now = System.currentTimeMillis();
        if (now - lastProbeAtMs < PROBE_CACHE_TTL_MS) {
            return lastProbeReachable;
        }
        boolean reachable = probeSetupStatus(CONTEXTUAL_INTELLIGENCE_DEFAULT_URL);
        lastProbeReachable = reachable;
        lastProbeAtMs = now;
        return reachable;
    }

    static boolean probeSetupStatus(String baseUrl) {
        HttpURLConnection conn = null;
        try {
            URI uri = URI.create(baseUrl.replaceAll("/+$", "") + "/api/setup/status");
            conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(PROBE_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(PROBE_READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (Exception ignored) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    static String normalizeUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim().replaceAll("/+$", "");
        try {
            URI uri = URI.create(trimmed);
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            return trimmed;
        } catch (Exception ignored) {
            return null;
        }
    }
}
