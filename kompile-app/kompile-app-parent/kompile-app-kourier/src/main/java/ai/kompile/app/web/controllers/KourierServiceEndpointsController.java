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
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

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
        String ciUrl = forCurrentRequest(status.activeContextualIntelligenceUrl());
        String crawlUrl = forCurrentRequest(status.activeCrawlManagerUrl());
        String codingUrl = forCurrentRequest(status.activeCodingToolsUrl());
        String chatUrl = forCurrentRequest(resolveChatUrl());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "kourier");
        body.put("adminUrl", "");
        body.put("chatUrl", chatUrl != null ? chatUrl : "");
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
        if ("chat".equalsIgnoreCase(persona) || "chat-harness".equalsIgnoreCase(persona)) {
            String chatUrl = forCurrentRequest(resolveChatUrl());
            boolean running = chatUrl != null && !chatUrl.isBlank();
            boolean configured = running || WebHarnessLauncher.isInstalled();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "chat");
            body.put("configured", configured);
            body.put("endpointUrl", running ? chatUrl : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            return ResponseEntity.ok(body);
        }
        if ("coding-tools".equalsIgnoreCase(persona) || "code".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.codingToolsRunning();
            String url = forCurrentRequest(status.activeCodingToolsUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "coding-tools");
            body.put("configured", running || status.codingToolsInstalled());
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            return ResponseEntity.ok(body);
        }
        if ("contextual-intelligence".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.contextualIntelligenceRunning();
            String url = forCurrentRequest(status.activeContextualIntelligenceUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "contextual-intelligence");
            body.put("configured", running || status.contextualIntelligenceInstalled());
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            return ResponseEntity.ok(body);
        }
        if ("crawl".equalsIgnoreCase(persona) || "crawl-manager".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.crawlManagerRunning();
            String url = forCurrentRequest(status.activeCrawlManagerUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "crawl");
            body.put("configured", running || status.crawlManagerInstalled());
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            return ResponseEntity.ok(body);
        }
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
