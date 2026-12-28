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
    public static final String CODING_TOOLS_MODULE = "coding-tools";
    public static final String KOURIER_MODULE = "kourier";
    public static final String CRAWL_MANAGER_MODULE = "crawl-manager";
    public static final String LOCAL_RUNTIME_MODULE = "local-runtime";

    public static final String CONTEXTUAL_INTELLIGENCE_COMPONENT_ID = "kompile-app-contextual-intelligence";
    public static final String CONTEXTUAL_INTELLIGENCE_JAR = "kompile-contextual-intelligence.jar";
    public static final String CONTEXTUAL_INTELLIGENCE_INFO_FILE = ".contextual-intelligence-info.json";
    public static final String CONTEXTUAL_INTELLIGENCE_URL_CONFIG_KEY = "contextualIntelligenceUrl";

    public static final String CODING_TOOLS_COMPONENT_ID = "kompile-app-coding-tools";
    public static final String CODING_TOOLS_JAR = "kompile-coding-tools.jar";
    public static final String CODING_TOOLS_INFO_FILE = ".coding-tools-info.json";
    public static final String CODING_TOOLS_URL_CONFIG_KEY = "codingToolsUrl";

    public static final String KOURIER_COMPONENT_ID = "kompile-app-kourier";
    public static final String KOURIER_JAR = "kompile-kourier.jar";
    public static final String KOURIER_INFO_FILE = ".kourier-info.json";
    public static final String KOURIER_URL_CONFIG_KEY = "kourierUrl";

    public static final String CRAWL_MANAGER_COMPONENT_ID = "kompile-app-crawl-manager";
    public static final String CRAWL_MANAGER_JAR = "kompile-crawl-manager.jar";
    public static final String CRAWL_MANAGER_INFO_FILE = ".crawl-manager-dist-info.json";
    public static final String CRAWL_MANAGER_URL_CONFIG_KEY = "crawlUrl";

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

    public static final int CRAWL_MANAGER_DEFAULT_PORT = 8082;
    public static final String CRAWL_MANAGER_DEFAULT_URL =
            "http://localhost:" + CRAWL_MANAGER_DEFAULT_PORT;
    public static final String CRAWL_MANAGER_URL_PROPERTY = "kompile.crawl-manager.url";
    public static final String CRAWL_MANAGER_URL_ENV = "KOMPILE_CRAWL_MANAGER_URL";
    public static final String CRAWL_MANAGER_PROBE_PROPERTY = "kompile.crawl-manager.probe";

    public static final int CODING_TOOLS_DEFAULT_PORT = 8084;
    public static final String CODING_TOOLS_DEFAULT_URL =
            "http://localhost:" + CODING_TOOLS_DEFAULT_PORT;
    public static final String CODING_TOOLS_URL_PROPERTY = "kompile.coding-tools.url";
    public static final String CODING_TOOLS_URL_ENV = "KOMPILE_CODING_TOOLS_URL";
    public static final String CODING_TOOLS_PROBE_PROPERTY = "kompile.coding-tools.probe";

    public static final int KOURIER_DEFAULT_PORT = 8085;
    public static final String KOURIER_DEFAULT_URL =
            "http://localhost:" + KOURIER_DEFAULT_PORT;
    public static final String KOURIER_URL_PROPERTY = "kompile.kourier.url";
    public static final String KOURIER_URL_ENV = "KOMPILE_KOURIER_URL";
    public static final String KOURIER_PROBE_PROPERTY = "kompile.kourier.probe";

    /**
     * API path prefixes served by {@code kompile-app-kourier} (:8085) when running
     * alongside a slim harness.
     */
    public static final List<String> KOURIER_ROUTE_PREFIXES = List.of(
            "/api/kourier"
    );

    /**
     * API path prefixes served by {@code kompile-app-coding-tools} (:8084) when running
     * alongside a slim harness.
     */
    public static final List<String> CODING_TOOLS_ROUTE_PREFIXES = List.of(
            "/api/diff-index",
            "/api/drafts",
            "/api/code-reviews",
            "/api/coding/conversations",
            "/api/coding/code-index",
            "/api/git"
    );

    /**
     * API path prefixes served by {@code kompile-app-crawl-manager} (:8082, the job-pool crawl
     * manager persona) when running alongside a slim harness.
     */
    public static final List<String> CRAWL_MANAGER_ROUTE_PREFIXES = List.of(
            "/api/unified-crawl",
            "/api/crawlers",
            "/api/crawl-events",
            "/api/ingest",
            "/api/indexing",
            "/api/indexer",
            "/api/enrichment",
            "/api/schedules",
            "/api/sync",
            "/api/source-providers",
            "/api/chunk-manager",
            "/api/vector-population"
    );

    /**
     * API path prefixes served by {@code kompile-app-contextual-intelligence} that the slim
     * chat harness routes to it when running. Kept aligned with
     * {@code service-endpoint-routing.ts}.
     */
    public static final List<String> CONTEXTUAL_INTELLIGENCE_ROUTE_PREFIXES = List.of(
            "/api/graph",
            "/api/graph-rag",
            "/api/graph-extraction",
            "/api/graph-eval",
            "/api/graph-health",
            "/api/graph-maintenance",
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
            "/api/fact-sheets",
            "/api/attribution",
            "/api/entity-resolution",
            "/api/events/observation"
    );

    private static final long PROBE_CACHE_TTL_MS = 5_000L;
    private static final int PROBE_CONNECT_TIMEOUT_MS = 200;
    private static final int PROBE_READ_TIMEOUT_MS = 250;

    private static volatile long lastProbeAtMs = 0L;
    private static volatile boolean lastProbeReachable = false;
    private static volatile long lastCrawlProbeAtMs = 0L;
    private static volatile boolean lastCrawlProbeReachable = false;
    private static volatile long lastCodingToolsProbeAtMs = 0L;
    private static volatile boolean lastCodingToolsProbeReachable = false;
    private static volatile long lastKourierProbeAtMs = 0L;
    private static volatile boolean lastKourierProbeReachable = false;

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
            boolean localRuntimeInstalled,
            boolean crawlManagerInstalled,
            boolean crawlManagerRunning,
            String crawlManagerUrl,
            Source crawlManagerSource,
            boolean codingToolsInstalled,
            boolean codingToolsRunning,
            String codingToolsUrl,
            Source codingToolsSource,
            boolean kourierInstalled,
            boolean kourierRunning,
            String kourierUrl,
            Source kourierSource) {

        /** Backwards-compatible 5-arg constructor (Crawl Manager, Coding Tools & Kourier undetected). */
        public Status(
                boolean contextualIntelligenceInstalled,
                boolean contextualIntelligenceRunning,
                String contextualIntelligenceUrl,
                Source contextualIntelligenceSource,
                boolean localRuntimeInstalled) {
            this(contextualIntelligenceInstalled, contextualIntelligenceRunning, contextualIntelligenceUrl,
                    contextualIntelligenceSource, localRuntimeInstalled,
                    false, false, null, Source.NONE,
                    false, false, null, Source.NONE,
                    false, false, null, Source.NONE);
        }

        /** Backwards-compatible 9-arg constructor (Coding Tools & Kourier undetected). */
        public Status(
                boolean contextualIntelligenceInstalled,
                boolean contextualIntelligenceRunning,
                String contextualIntelligenceUrl,
                Source contextualIntelligenceSource,
                boolean localRuntimeInstalled,
                boolean crawlManagerInstalled,
                boolean crawlManagerRunning,
                String crawlManagerUrl,
                Source crawlManagerSource) {
            this(contextualIntelligenceInstalled, contextualIntelligenceRunning, contextualIntelligenceUrl,
                    contextualIntelligenceSource, localRuntimeInstalled,
                    crawlManagerInstalled, crawlManagerRunning, crawlManagerUrl, crawlManagerSource,
                    false, false, null, Source.NONE,
                    false, false, null, Source.NONE);
        }

        /** Backwards-compatible 13-arg constructor (Kourier undetected). */
        public Status(
                boolean contextualIntelligenceInstalled,
                boolean contextualIntelligenceRunning,
                String contextualIntelligenceUrl,
                Source contextualIntelligenceSource,
                boolean localRuntimeInstalled,
                boolean crawlManagerInstalled,
                boolean crawlManagerRunning,
                String crawlManagerUrl,
                Source crawlManagerSource,
                boolean codingToolsInstalled,
                boolean codingToolsRunning,
                String codingToolsUrl,
                Source codingToolsSource) {
            this(contextualIntelligenceInstalled, contextualIntelligenceRunning, contextualIntelligenceUrl,
                    contextualIntelligenceSource, localRuntimeInstalled,
                    crawlManagerInstalled, crawlManagerRunning, crawlManagerUrl, crawlManagerSource,
                    codingToolsInstalled, codingToolsRunning, codingToolsUrl, codingToolsSource,
                    false, false, null, Source.NONE);
        }

        /** Active URL when Contextual Intelligence is running/configured, else {@code null}. */
        public String activeContextualIntelligenceUrl() {
            return contextualIntelligenceRunning && contextualIntelligenceUrl != null
                    && !contextualIntelligenceUrl.isBlank()
                    ? contextualIntelligenceUrl
                    : null;
        }

        /** Active URL when job-pool Crawl Manager (:8082) is running/configured, else {@code null}. */
        public String activeCrawlManagerUrl() {
            return crawlManagerRunning && crawlManagerUrl != null && !crawlManagerUrl.isBlank()
                    ? crawlManagerUrl
                    : null;
        }

        /** Active URL when Coding Tools (:8084) is running/configured, else {@code null}. */
        public String activeCodingToolsUrl() {
            return codingToolsRunning && codingToolsUrl != null && !codingToolsUrl.isBlank()
                    ? codingToolsUrl
                    : null;
        }

        /** Active URL when Kourier (:8085) is running/configured, else {@code null}. */
        public String activeKourierUrl() {
            return kourierRunning && kourierUrl != null && !kourierUrl.isBlank()
                    ? kourierUrl
                    : null;
        }

        /** Summary map of companion modules detected on disk or classpath. */
        public Map<String, Boolean> installedModules() {
            Map<String, Boolean> modules = new LinkedHashMap<>();
            modules.put(CONTEXTUAL_INTELLIGENCE_MODULE, contextualIntelligenceInstalled);
            modules.put(CODING_TOOLS_MODULE, codingToolsInstalled);
            modules.put(KOURIER_MODULE, kourierInstalled);
            modules.put(CRAWL_MANAGER_MODULE, crawlManagerInstalled);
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

        /**
         * Prefix-to-persona route table for {@code /api/service-endpoints} when Crawl Manager
         * (:8082) is running, or an empty map when stopped.
         */
        public Map<String, String> crawlManagerRoutes() {
            if (!crawlManagerRunning || activeCrawlManagerUrl() == null) {
                return Map.of();
            }
            Map<String, String> routes = new LinkedHashMap<>();
            for (String prefix : CRAWL_MANAGER_ROUTE_PREFIXES) {
                routes.put(prefix, "crawl");
            }
            return Map.copyOf(routes);
        }

        /**
         * Prefix-to-persona route table for {@code /api/service-endpoints} when Coding Tools
         * (:8084) is running, or an empty map when stopped.
         */
        public Map<String, String> codingToolsRoutes() {
            if (!codingToolsRunning || activeCodingToolsUrl() == null) {
                return Map.of();
            }
            Map<String, String> routes = new LinkedHashMap<>();
            for (String prefix : CODING_TOOLS_ROUTE_PREFIXES) {
                routes.put(prefix, CODING_TOOLS_MODULE);
            }
            return Map.copyOf(routes);
        }

        /**
         * Prefix-to-persona route table for {@code /api/service-endpoints} when Kourier
         * (:8085) is running, or an empty map when stopped.
         */
        public Map<String, String> kourierRoutes() {
            if (!kourierRunning || activeKourierUrl() == null) {
                return Map.of();
            }
            Map<String, String> routes = new LinkedHashMap<>();
            for (String prefix : KOURIER_ROUTE_PREFIXES) {
                routes.put(prefix, KOURIER_MODULE);
            }
            return Map.copyOf(routes);
        }

        /** Combined route table for all running companion modules. */
        public Map<String, String> companionRoutes() {
            Map<String, String> routes = new LinkedHashMap<>();
            routes.putAll(contextualIntelligenceRoutes());
            routes.putAll(crawlManagerRoutes());
            routes.putAll(codingToolsRoutes());
            routes.putAll(kourierRoutes());
            return Map.copyOf(routes);
        }
    }

    /** Detect companion modules using the current runtime environment, install roots, and registry. */
    public static Status detect() {
        List<Path> roots = candidateInstallRoots();
        boolean ciInstalled = isContextualIntelligenceInstalled(roots);
        boolean crawlInstalled = isCrawlManagerInstalled(roots);
        boolean codingInstalled = isCodingToolsInstalled(roots);
        boolean kourierInstalled = isKourierInstalled(roots);
        boolean lrInstalled = isLocalRuntimeInstalled(roots, isLocalRuntimeOnClasspath());
        return detect(
                ciInstalled,
                lrInstalled,
                System.getProperty(CONTEXTUAL_INTELLIGENCE_URL_PROPERTY),
                System.getenv(CONTEXTUAL_INTELLIGENCE_URL_ENV),
                readConfiguredUrl(CONTEXTUAL_INTELLIGENCE_URL_CONFIG_KEY),
                discoverRegisteredUrl(CONTEXTUAL_INTELLIGENCE_COMPONENT_ID, CONTEXTUAL_INTELLIGENCE_MODULE),
                isProbeEnabled(CONTEXTUAL_INTELLIGENCE_PROBE_PROPERTY)
                        ? CompanionModuleDetector::probeDefaultLocalPortCached : () -> false,
                crawlInstalled,
                System.getProperty(CRAWL_MANAGER_URL_PROPERTY),
                System.getenv(CRAWL_MANAGER_URL_ENV),
                readConfiguredUrl(CRAWL_MANAGER_URL_CONFIG_KEY),
                discoverRegisteredUrl(CRAWL_MANAGER_COMPONENT_ID, CRAWL_MANAGER_MODULE),
                isProbeEnabled(CRAWL_MANAGER_PROBE_PROPERTY)
                        ? CompanionModuleDetector::probeDefaultCrawlPortCached : () -> false,
                codingInstalled,
                System.getProperty(CODING_TOOLS_URL_PROPERTY),
                System.getenv(CODING_TOOLS_URL_ENV),
                readConfiguredUrl(CODING_TOOLS_URL_CONFIG_KEY),
                discoverRegisteredUrl(CODING_TOOLS_COMPONENT_ID, CODING_TOOLS_MODULE),
                isProbeEnabled(CODING_TOOLS_PROBE_PROPERTY)
                        ? CompanionModuleDetector::probeDefaultCodingToolsPortCached : () -> false,
                kourierInstalled,
                System.getProperty(KOURIER_URL_PROPERTY),
                System.getenv(KOURIER_URL_ENV),
                readConfiguredUrl(KOURIER_URL_CONFIG_KEY),
                discoverRegisteredUrl(KOURIER_COMPONENT_ID, KOURIER_MODULE),
                isProbeEnabled(KOURIER_PROBE_PROPERTY)
                        ? CompanionModuleDetector::probeDefaultKourierPortCached : () -> false);
    }

    /** Deterministic seam for unit tests — Contextual Intelligence only (backwards-compatible). */
    public static Status detect(
            boolean contextualIntelligenceInstalled,
            boolean localRuntimeInstalled,
            String propertyUrl,
            String envUrl,
            String managedConfigUrl,
            String registeredInstanceUrl,
            BooleanSupplier localPortProbe) {
        return detect(contextualIntelligenceInstalled, localRuntimeInstalled,
                propertyUrl, envUrl, managedConfigUrl, registeredInstanceUrl, localPortProbe,
                false, null, null, null, null, () -> false,
                false, null, null, null, null, () -> false);
    }

    /** Deterministic seam for unit tests covering Contextual Intelligence and Crawl Manager. */
    public static Status detect(
            boolean contextualIntelligenceInstalled,
            boolean localRuntimeInstalled,
            String ciPropertyUrl,
            String ciEnvUrl,
            String ciManagedConfigUrl,
            String ciRegisteredInstanceUrl,
            BooleanSupplier ciLocalPortProbe,
            boolean crawlManagerInstalled,
            String crawlPropertyUrl,
            String crawlEnvUrl,
            String crawlManagedConfigUrl,
            String crawlRegisteredInstanceUrl,
            BooleanSupplier crawlLocalPortProbe) {
        return detect(contextualIntelligenceInstalled, localRuntimeInstalled,
                ciPropertyUrl, ciEnvUrl, ciManagedConfigUrl, ciRegisteredInstanceUrl, ciLocalPortProbe,
                crawlManagerInstalled, crawlPropertyUrl, crawlEnvUrl, crawlManagedConfigUrl,
                crawlRegisteredInstanceUrl, crawlLocalPortProbe,
                false, null, null, null, null, () -> false);
    }

    /** Deterministic seam for unit tests covering Contextual Intelligence, Crawl Manager, and Coding Tools. */
    public static Status detect(
            boolean contextualIntelligenceInstalled,
            boolean localRuntimeInstalled,
            String ciPropertyUrl,
            String ciEnvUrl,
            String ciManagedConfigUrl,
            String ciRegisteredInstanceUrl,
            BooleanSupplier ciLocalPortProbe,
            boolean crawlManagerInstalled,
            String crawlPropertyUrl,
            String crawlEnvUrl,
            String crawlManagedConfigUrl,
            String crawlRegisteredInstanceUrl,
            BooleanSupplier crawlLocalPortProbe,
            boolean codingToolsInstalled,
            String codingPropertyUrl,
            String codingEnvUrl,
            String codingManagedConfigUrl,
            String codingRegisteredInstanceUrl,
            BooleanSupplier codingLocalPortProbe) {
        return detect(
                contextualIntelligenceInstalled, localRuntimeInstalled,
                ciPropertyUrl, ciEnvUrl, ciManagedConfigUrl, ciRegisteredInstanceUrl, ciLocalPortProbe,
                crawlManagerInstalled, crawlPropertyUrl, crawlEnvUrl, crawlManagedConfigUrl,
                crawlRegisteredInstanceUrl, crawlLocalPortProbe,
                codingToolsInstalled, codingPropertyUrl, codingEnvUrl, codingManagedConfigUrl,
                codingRegisteredInstanceUrl, codingLocalPortProbe,
                false, null, null, null, null, () -> false);
    }

    /** Full deterministic seam for unit tests covering Contextual Intelligence, Crawl Manager, Coding Tools, and Kourier. */
    public static Status detect(
            boolean contextualIntelligenceInstalled,
            boolean localRuntimeInstalled,
            String ciPropertyUrl,
            String ciEnvUrl,
            String ciManagedConfigUrl,
            String ciRegisteredInstanceUrl,
            BooleanSupplier ciLocalPortProbe,
            boolean crawlManagerInstalled,
            String crawlPropertyUrl,
            String crawlEnvUrl,
            String crawlManagedConfigUrl,
            String crawlRegisteredInstanceUrl,
            BooleanSupplier crawlLocalPortProbe,
            boolean codingToolsInstalled,
            String codingPropertyUrl,
            String codingEnvUrl,
            String codingManagedConfigUrl,
            String codingRegisteredInstanceUrl,
            BooleanSupplier codingLocalPortProbe,
            boolean kourierInstalled,
            String kourierPropertyUrl,
            String kourierEnvUrl,
            String kourierManagedConfigUrl,
            String kourierRegisteredInstanceUrl,
            BooleanSupplier kourierLocalPortProbe) {
        EndpointResolution ci = resolveEndpoint(
                contextualIntelligenceInstalled, CONTEXTUAL_INTELLIGENCE_DEFAULT_URL,
                ciPropertyUrl, ciEnvUrl, ciManagedConfigUrl, ciRegisteredInstanceUrl, ciLocalPortProbe);
        EndpointResolution crawl = resolveEndpoint(
                crawlManagerInstalled, CRAWL_MANAGER_DEFAULT_URL,
                crawlPropertyUrl, crawlEnvUrl, crawlManagedConfigUrl, crawlRegisteredInstanceUrl, crawlLocalPortProbe);
        EndpointResolution coding = resolveEndpoint(
                codingToolsInstalled, CODING_TOOLS_DEFAULT_URL,
                codingPropertyUrl, codingEnvUrl, codingManagedConfigUrl, codingRegisteredInstanceUrl, codingLocalPortProbe);
        EndpointResolution kourier = resolveEndpoint(
                kourierInstalled, KOURIER_DEFAULT_URL,
                kourierPropertyUrl, kourierEnvUrl, kourierManagedConfigUrl, kourierRegisteredInstanceUrl, kourierLocalPortProbe);
        return new Status(
                contextualIntelligenceInstalled || ci.running(),
                ci.running(), ci.url(), ci.source(),
                localRuntimeInstalled,
                crawlManagerInstalled || crawl.running(),
                crawl.running(), crawl.url(), crawl.source(),
                codingToolsInstalled || coding.running(),
                coding.running(), coding.url(), coding.source(),
                kourierInstalled || kourier.running(),
                kourier.running(), kourier.url(), kourier.source());
    }

    private record EndpointResolution(boolean running, String url, Source source) { }

    private static EndpointResolution resolveEndpoint(
            boolean installed,
            String defaultUrl,
            String propertyUrl,
            String envUrl,
            String managedConfigUrl,
            String registeredInstanceUrl,
            BooleanSupplier localPortProbe) {
        String url = normalizeUrl(propertyUrl);
        if (url != null) {
            return new EndpointResolution(true, url, Source.SYSTEM_PROPERTY);
        }
        url = normalizeUrl(envUrl);
        if (url != null) {
            return new EndpointResolution(true, url, Source.ENVIRONMENT);
        }
        url = normalizeUrl(managedConfigUrl);
        if (url != null) {
            return new EndpointResolution(true, url, Source.MANAGED_CONFIG);
        }
        url = normalizeUrl(registeredInstanceUrl);
        if (url != null) {
            return new EndpointResolution(true, url, Source.MANAGED_INSTANCE);
        }
        if (installed && localPortProbe != null && localPortProbe.getAsBoolean()) {
            return new EndpointResolution(true, defaultUrl, Source.LOCAL_PROBE);
        }
        return new EndpointResolution(false, null, Source.NONE);
    }

    /** Check whether Crawl Manager (:8082) artifacts exist under any of the given install roots. */
    public static boolean isCrawlManagerInstalled(List<Path> installRoots) {
        if (installRoots == null) {
            return false;
        }
        for (Path root : installRoots) {
            if (root == null) {
                continue;
            }
            if (Files.isRegularFile(root.resolve("lib").resolve(CRAWL_MANAGER_JAR))
                    || Files.isRegularFile(root.resolve(CRAWL_MANAGER_JAR))
                    || Files.isRegularFile(root.resolve(CRAWL_MANAGER_INFO_FILE))) {
                return true;
            }
            Path componentDir = root.resolve("components").resolve(CRAWL_MANAGER_COMPONENT_ID);
            if (containsJar(componentDir)) {
                return true;
            }
        }
        return false;
    }

    /** Check whether Coding Tools (:8084) artifacts exist under any of the given install roots. */
    public static boolean isCodingToolsInstalled(List<Path> installRoots) {
        if (installRoots == null) {
            return false;
        }
        for (Path root : installRoots) {
            if (root == null) {
                continue;
            }
            if (Files.isRegularFile(root.resolve("lib").resolve(CODING_TOOLS_JAR))
                    || Files.isRegularFile(root.resolve(CODING_TOOLS_JAR))
                    || Files.isRegularFile(root.resolve(CODING_TOOLS_INFO_FILE))) {
                return true;
            }
            Path componentDir = root.resolve("components").resolve(CODING_TOOLS_COMPONENT_ID);
            if (containsJar(componentDir)) {
                return true;
            }
        }
        return false;
    }

    /** Check whether Kourier (:8085) artifacts exist under any of the given install roots. */
    public static boolean isKourierInstalled(List<Path> installRoots) {
        if (installRoots == null) {
            return false;
        }
        for (Path root : installRoots) {
            if (root == null) {
                continue;
            }
            if (Files.isRegularFile(root.resolve("lib").resolve(KOURIER_JAR))
                    || Files.isRegularFile(root.resolve(KOURIER_JAR))
                    || Files.isRegularFile(root.resolve(KOURIER_INFO_FILE))) {
                return true;
            }
            Path componentDir = root.resolve("components").resolve(KOURIER_COMPONENT_ID);
            if (containsJar(componentDir)) {
                return true;
            }
        }
        return false;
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

    /** Clear cached loopback probe results (for tests or right after starting/stopping a process). */
    public static void clearProbeCache() {
        lastProbeAtMs = 0L;
        lastProbeReachable = false;
        lastCrawlProbeAtMs = 0L;
        lastCrawlProbeReachable = false;
        lastCodingToolsProbeAtMs = 0L;
        lastCodingToolsProbeReachable = false;
        lastKourierProbeAtMs = 0L;
        lastKourierProbeReachable = false;
    }

    /**
     * Resolve the job-pool Crawl Manager (:8082) base URL for CLI/MCP tool wiring.
     *
     * <p>Preserves the boundary between the two crawl execution models:</p>
     * <ul>
     *   <li><b>Folder-local crawl ({@code localRuntimePresent == true})</b>: stays authoritative
     *       in-process against {@code .kompile/} unless the user explicitly overrides with
     *       {@code --url}, {@code -Dkompile.crawl-manager.url}, {@code KOMPILE_CRAWL_MANAGER_URL},
     *       or managed {@code crawlUrl} config. A background Crawl Manager instance never silently
     *       hijacks folder-local crawls.</li>
     *   <li><b>Job-pool Crawl Manager ({@code localRuntimePresent == false}, slim harness)</b>:
     *       any running Crawl Manager (:8082, detected via property/env/config/registry/probe)
     *       activates {@code crawl_*} tools over pure-JDK HTTP automatically.</li>
     * </ul>
     */
    public static String resolveCrawlManagerForCli(
            String appBaseUrl, boolean localRuntimePresent, Status status) {
        if (appBaseUrl != null && !appBaseUrl.isBlank()) {
            return null;
        }
        if (status == null || !status.crawlManagerRunning()) {
            return null;
        }
        if (localRuntimePresent) {
            boolean explicit = switch (status.crawlManagerSource()) {
                case SYSTEM_PROPERTY, ENVIRONMENT, MANAGED_CONFIG -> true;
                case MANAGED_INSTANCE, LOCAL_PROBE, NONE -> false;
            };
            return explicit ? status.activeCrawlManagerUrl() : null;
        }
        return status.activeCrawlManagerUrl();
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

    private static String readConfiguredUrl(String configKey) {
        try {
            Path configPath = KompileHome.configDirectory().toPath().resolve(ServiceEndpointsConfigManager.FILENAME);
            if (!Files.isRegularFile(configPath)) {
                return null;
            }
            JsonNode root = JsonUtils.standardMapper().readTree(configPath.toFile());
            JsonNode node = root.get(configKey);
            return node != null && node.isTextual() ? normalizeUrl(node.asText()) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String discoverRegisteredUrl(String componentId, String moduleAlias) {
        try {
            InstanceInfo info = InstanceRegistry.findByType(componentId);
            if (info == null) {
                info = InstanceRegistry.findByType(moduleAlias);
            }
            return info != null ? normalizeUrl(info.getUrl()) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isProbeEnabled(String propertyName) {
        String raw = System.getProperty(propertyName);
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

    private static boolean probeDefaultCrawlPortCached() {
        long now = System.currentTimeMillis();
        if (now - lastCrawlProbeAtMs < PROBE_CACHE_TTL_MS) {
            return lastCrawlProbeReachable;
        }
        boolean reachable = probeSetupStatus(CRAWL_MANAGER_DEFAULT_URL);
        lastCrawlProbeReachable = reachable;
        lastCrawlProbeAtMs = now;
        return reachable;
    }

    private static boolean probeDefaultCodingToolsPortCached() {
        long now = System.currentTimeMillis();
        if (now - lastCodingToolsProbeAtMs < PROBE_CACHE_TTL_MS) {
            return lastCodingToolsProbeReachable;
        }
        boolean reachable = probeSetupStatus(CODING_TOOLS_DEFAULT_URL);
        lastCodingToolsProbeReachable = reachable;
        lastCodingToolsProbeAtMs = now;
        return reachable;
    }

    private static boolean probeDefaultKourierPortCached() {
        long now = System.currentTimeMillis();
        if (now - lastKourierProbeAtMs < PROBE_CACHE_TTL_MS) {
            return lastKourierProbeReachable;
        }
        boolean reachable = probeSetupStatus(KOURIER_DEFAULT_URL);
        lastKourierProbeReachable = reachable;
        lastKourierProbeAtMs = now;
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
