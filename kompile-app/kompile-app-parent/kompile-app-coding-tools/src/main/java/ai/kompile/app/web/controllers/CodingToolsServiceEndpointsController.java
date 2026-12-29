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
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Lightweight {@code /api/service-endpoints} endpoint for the standalone Coding Tools companion
 * app (:8084), surfacing links back to the Web Harness (:8081) and other running companions.
 */
@RestController
@RequestMapping("/api/service-endpoints")
@CrossOrigin(origins = "*")
public class CodingToolsServiceEndpointsController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;

    @Autowired
    public CodingToolsServiceEndpointsController() {
        this(CompanionModuleDetector::detect);
    }

    CodingToolsServiceEndpointsController(Supplier<CompanionModuleDetector.Status> moduleDetector) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> endpoints() {
        CompanionModuleDetector.Status status = moduleDetector.get();
        String ciUrl = forCurrentRequest(status.activeContextualIntelligenceUrl());
        String crawlUrl = forCurrentRequest(status.activeCrawlManagerUrl());
        String kourierUrl = forCurrentRequest(status.activeKourierUrl());
        String chatUrl = forCurrentRequest(resolveChatUrl());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "coding-tools");
        body.put("adminUrl", "");
        body.put("chatUrl", chatUrl != null ? chatUrl : "");
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("contextualIntelligenceUrl", ciUrl != null ? ciUrl : "");
        body.put("codingToolsUrl", "");
        body.put("kourierUrl", kourierUrl != null ? kourierUrl : "");
        body.put("stagingUrl", "");
        body.put("servingUrl", "");
        body.put("routes", Map.of());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/dependencies/{persona}")
    public ResponseEntity<Map<String, Object>> dependency(@PathVariable String persona) {
        boolean isCodingTools = "coding-tools".equalsIgnoreCase(persona)
                || "code".equalsIgnoreCase(persona);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dependency", persona);
        body.put("configured", isCodingTools);
        body.put("endpointUrl", "");
        body.put("reachable", isCodingTools);
        body.put("statusCode", isCodingTools ? 200 : 0);
        return ResponseEntity.ok(body);
    }

    private static String resolveChatUrl() {
        String live = WebHarnessLauncher.discoverLiveUrl();
        return live != null && !live.isBlank() ? live : "";
    }

    private static String forCurrentRequest(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        if (attrs instanceof ServletRequestAttributes sra) {
            HttpServletRequest req = sra.getRequest();
            return WebHarnessLauncher.rewriteLoopbackUrlForRequest(url, req.getScheme(), req.getServerName());
        }
        return url;
    }
}
