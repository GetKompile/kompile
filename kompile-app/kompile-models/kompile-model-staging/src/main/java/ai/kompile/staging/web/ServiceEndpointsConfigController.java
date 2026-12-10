/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.staging.web;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.interop.AppInteropRegistry;
import ai.kompile.cli.common.interop.AppInteropRegistry.AppPeerStatus;
import ai.kompile.cli.common.interop.AppInteropRegistry.InteropTopology;
import ai.kompile.cli.common.interop.KompileAppId;
import ai.kompile.cli.common.routing.KompileService;
import ai.kompile.cli.common.routing.ServiceEndpointsConfigManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Model Staging's UI/CLI surface for the project-managed service topology.
 *
 * <p>The serving child is an independently launched dependency, so both the UI
 * and the OpenAI compatibility bridge read the same {@code service-endpoints.json}
 * file instead of relying on Spring-only configuration.</p>
 */
@RestController
@RequestMapping("/api/service-endpoints")
public class ServiceEndpointsConfigController {

    private static final Logger log = LoggerFactory.getLogger(ServiceEndpointsConfigController.class);
    private static final Set<String> URL_KEYS = Set.of(
            KompileService.ADMIN.configKey(),
            KompileService.CHAT.configKey(),
            KompileService.CRAWL.configKey(),
            ServiceEndpointsConfigManager.STAGING_URL_KEY,
            ServiceEndpointsConfigManager.SERVING_URL_KEY);

    private final ServiceEndpointsConfigManager configManager;
    private final AppInteropRegistry interopRegistry;

    @Autowired
    public ServiceEndpointsConfigController() {
        this(ServiceEndpointsConfigManager.forProjectDirectory(
                KompileHome.resolvedProjectDirectory().toPath()),
                new AppInteropRegistry());
    }

    ServiceEndpointsConfigController(ServiceEndpointsConfigManager configManager) {
        this(configManager, null);
    }

    ServiceEndpointsConfigController(
            ServiceEndpointsConfigManager configManager,
            AppInteropRegistry interopRegistry) {
        this.configManager = configManager;
        this.interopRegistry = interopRegistry;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        try {
            Map<String, Object> body = new LinkedHashMap<>(configManager.currentAsMap());
            if (interopRegistry != null) {
                InteropTopology topo = interopRegistry.discoverTopology(KompileAppId.MODEL_STAGING);
                fillIfBlank(body, KompileService.CHAT.configKey(), topo.peer(KompileAppId.CHAT_HARNESS));
                fillIfBlank(body, "contextualIntelligenceUrl", topo.peer(KompileAppId.CONTEXTUAL_INTELLIGENCE));
                fillIfBlank(body, "codingToolsUrl", topo.peer(KompileAppId.CODING_TOOLS));
            }
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            log.error("Error reading service endpoints", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    private static void fillIfBlank(Map<String, Object> body, String key, AppPeerStatus peer) {
        if (peer == null || peer.self() || !peer.running() || peer.url() == null || peer.url().isBlank()) {
            return;
        }
        Object existing = body.get(key);
        if (existing == null || existing.toString().isBlank()) {
            body.put(key, peer.url());
        }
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
