/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.WebHarnessLauncher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

@RestController
@RequestMapping("/api/service-endpoints")
@CrossOrigin(origins = "*")
public class KourierServiceEndpointsController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;

    @Autowired
    public KourierServiceEndpointsController() {
        this(CompanionModuleDetector::detect);
    }

    KourierServiceEndpointsController(Supplier<CompanionModuleDetector.Status> moduleDetector) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> endpoints() {
        CompanionModuleDetector.Status status = moduleDetector.get();
        String ciUrl = status.activeContextualIntelligenceUrl();
        String crawlUrl = status.activeCrawlManagerUrl();
        String codingUrl = status.activeCodingToolsUrl();
        String chatUrl = resolveChatUrl();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "kourier");
        body.put("adminUrl", "");
        body.put("chatUrl", chatUrl);
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("contextualIntelligenceUrl", ciUrl != null ? ciUrl : "");
        body.put("codingToolsUrl", codingUrl != null ? codingUrl : "");
        body.put("kourierUrl", "");
        body.put("stagingUrl", "");
        body.put("servingUrl", "");
        body.put("routes", Map.of());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/dependencies/{persona}")
    public ResponseEntity<Map<String, Object>> dependency(@PathVariable String persona) {
        boolean isKourier = "kourier".equalsIgnoreCase(persona)
                || "inbox".equalsIgnoreCase(persona)
                || "schedule-inbox".equalsIgnoreCase(persona);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dependency", persona);
        body.put("configured", isKourier);
        body.put("endpointUrl", "");
        body.put("reachable", isKourier);
        body.put("statusCode", isKourier ? 200 : 0);
        return ResponseEntity.ok(body);
    }

    private static String resolveChatUrl() {
        String live = WebHarnessLauncher.discoverLiveUrl();
        if (live != null && !live.isBlank()) return live;
        return "http://localhost:8081";
    }
}
