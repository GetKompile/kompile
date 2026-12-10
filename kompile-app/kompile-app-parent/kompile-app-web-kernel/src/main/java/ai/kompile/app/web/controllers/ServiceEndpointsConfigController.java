/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.routing.KompileService;
import ai.kompile.cli.common.routing.ServiceEndpointsConfigManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Shared UI/CLI surface for the managed {@code service-endpoints.json} deployment topology. */
@RestController
@RequestMapping("/api/service-endpoints")
@CrossOrigin(origins = "*")
public class ServiceEndpointsConfigController {

    private static final Logger log = LoggerFactory.getLogger(ServiceEndpointsConfigController.class);
    private static final Duration DEPENDENCY_TIMEOUT = Duration.ofSeconds(2);
    private static final Set<String> URL_KEYS = Set.of(
            KompileService.ADMIN.configKey(),
            KompileService.CHAT.configKey(),
            KompileService.CRAWL.configKey(),
            ServiceEndpointsConfigManager.STAGING_URL_KEY,
            ServiceEndpointsConfigManager.SERVING_URL_KEY);

    private final ServiceEndpointsConfigManager configManager;
    private final HttpClient dependencyHttpClient;
    private final Function<KompileService, String> liveInstanceLookup;

    /**
     * Runtime entry point. A fresh manager resolves the launcher-provided project root when this
     * persona belongs to a project, while a standalone Chat/Admin/Crawl process keeps using the
     * user's global managed configuration.
     */
    public ServiceEndpointsConfigController() {
        this(new ServiceEndpointsConfigManager(),
                HttpClient.newBuilder().connectTimeout(DEPENDENCY_TIMEOUT).build(),
                ServiceEndpointsConfigController::findRegisteredInstanceUrl);
    }

    /** Test seam for an isolated managed-config file. */
    ServiceEndpointsConfigController(ServiceEndpointsConfigManager configManager) {
        this(configManager, HttpClient.newBuilder().connectTimeout(DEPENDENCY_TIMEOUT).build(), service -> null);
    }

    /** Test seam for deterministic dependency probes. */
    ServiceEndpointsConfigController(ServiceEndpointsConfigManager configManager,
                                     HttpClient dependencyHttpClient) {
        this(configManager, dependencyHttpClient, service -> null);
    }

    /** Test seam with explicit live-instance discovery lookup. */
    ServiceEndpointsConfigController(ServiceEndpointsConfigManager configManager,
                                     HttpClient dependencyHttpClient,
                                     Function<KompileService, String> liveInstanceLookup) {
        this.configManager = configManager;
        this.dependencyHttpClient = dependencyHttpClient;
        this.liveInstanceLookup = liveInstanceLookup != null ? liveInstanceLookup : service -> null;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        try {
            ServiceEndpointsConfigManager.ServiceEndpointsConfig config = configManager.current();
            Map<String, Object> out = new LinkedHashMap<>(configManager.currentAsMap());
            for (KompileService service : KompileService.values()) {
                if (config.url(service) == null) {
                    String liveUrl = normalizeBaseUrl(liveInstanceLookup.apply(service));
                    if (liveUrl != null) {
                        out.put(service.configKey(), liveUrl);
                    }
                }
            }
            return ResponseEntity.ok(out);
        } catch (Exception e) {
            log.error("Error reading service endpoints", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * Shared, persona-local health view of a configured service dependency. The browser calls this
     * same-origin endpoint, and this process probes the managed target server-side, so a standalone
     * persona never needs to issue failing cross-origin requests merely to discover that an optional
     * Admin, Chat, Crawl, or Model Staging integration is offline.
     */
    @GetMapping("/dependencies/{dependency}")
    public ResponseEntity<Map<String, Object>> getDependencyStatus(
            @PathVariable("dependency") String dependency) {
        ServiceEndpointsConfigManager.ServiceEndpointsConfig config = configManager.current();
        if (ServiceEndpointsConfigManager.STAGING_URL_KEY
                .replace("Url", "").equalsIgnoreCase(dependency)) {
            return probeDependency(
                    "staging",
                    config.stagingUrl() != null,
                    config.effectiveStagingUrl(),
                    "/api/staging/status");
        }

        KompileService service = KompileService.fromId(dependency);
        if (service == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "dependency", dependency,
                    "error", "Unknown managed dependency: " + dependency));
        }
        String pinnedUrl = config.url(service);
        String liveUrl = pinnedUrl == null ? normalizeBaseUrl(liveInstanceLookup.apply(service)) : null;
        String effectiveUrl = pinnedUrl != null ? pinnedUrl
                : (liveUrl != null ? liveUrl : config.effectiveUrl(service));
        return probeDependency(
                service.id(),
                pinnedUrl != null || liveUrl != null,
                effectiveUrl,
                "/api/service-endpoints");
    }

    private static String findRegisteredInstanceUrl(KompileService service) {
        if (service == null) {
            return null;
        }
        try {
            List<InstanceInfo> candidates = new ArrayList<>();
            Path kompileHome = KompileHome.homeDirectory().toPath();
            if (service == KompileService.CHAT) {
                candidates.addAll(InstanceRegistry.listLiveWebInstances(kompileHome));
            } else {
                for (InstanceInfo info : InstanceRegistry.listLive(kompileHome)) {
                    if (service.componentId().equals(info.getType())) {
                        candidates.add(info);
                    }
                }
            }
            candidates.removeIf(info -> info == null || info.getUrl() == null || info.getUrl().isBlank());
            if (candidates.isEmpty()) {
                return null;
            }
            candidates.sort(Comparator.comparing(
                    (InstanceInfo info) -> info.getStartedAt() == null ? Instant.EPOCH : info.getStartedAt())
                    .reversed());
            if (candidates.size() == 1) {
                return candidates.get(0).getUrl();
            }
            HttpClient quickClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(800))
                    .build();
            for (InstanceInfo info : candidates) {
                String base = normalizeBaseUrl(info.getUrl());
                if (base == null) continue;
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(base + "/api/service-endpoints"))
                            .timeout(Duration.ofMillis(800))
                            .GET()
                            .build();
                    HttpResponse<Void> resp = quickClient.send(req, HttpResponse.BodyHandlers.discarding());
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        return base;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception ignored) {
                    // Try next live candidate.
                }
            }
            return candidates.get(0).getUrl();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private ResponseEntity<Map<String, Object>> probeDependency(
            String dependency,
            boolean configured,
            String endpointUrl,
            String healthPath) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("dependency", dependency);
        status.put("configured", configured);
        status.put("endpointUrl", endpointUrl);

        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpointUrl + healthPath))
                    .timeout(DEPENDENCY_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<Void> response = dependencyHttpClient.send(
                    request, HttpResponse.BodyHandlers.discarding());
            int statusCode = response.statusCode();
            status.put("reachable", statusCode >= 200 && statusCode < 300);
            status.put("statusCode", statusCode);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status.put("reachable", false);
            status.put("statusCode", 0);
            status.put("error", dependency + " dependency probe was interrupted");
        } catch (Exception e) {
            status.put("reachable", false);
            status.put("statusCode", 0);
            status.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return ResponseEntity.ok(status);
    }

    @PostMapping
    public ResponseEntity<?> updateConfig(@RequestBody(required = false) Map<String, Object> updates) {
        try {
            Map<String, Object> normalized = new LinkedHashMap<>();
            if (updates != null) {
                for (String key : URL_KEYS) {
                    if (!updates.containsKey(key)) {
                        continue;
                    }
                    String url = ServiceEndpointsConfigManager.SERVING_URL_KEY.equals(key)
                            ? ServiceEndpointsConfigManager.requireLoopbackServingBaseUrl(updates.get(key))
                            : ServiceEndpointsConfigManager.requireHttpBaseUrl(key, updates.get(key));
                    normalized.put(key, url);
                }
            }
            return ResponseEntity.ok(configManager.update(normalized));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.error("Error updating service endpoints", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

}
