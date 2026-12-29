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
 * Lightweight {@code /api/service-endpoints} endpoint for the slim chat harness webapp.
 *
 * <p>Keeps browser chat calls same-origin while automatically routing graph, ontology,
 * fact-sheet, grounding, and reasoning-trace API prefixes to a detected running
 * {@code kompile-app-contextual-intelligence} companion.</p>
 */
@RestController
@RequestMapping("/api/service-endpoints")
@CrossOrigin(origins = "*")
public class HarnessServiceEndpointsController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;

    @Autowired
    public HarnessServiceEndpointsController() {
        this(CompanionModuleDetector::detect);
    }

    HarnessServiceEndpointsController(Supplier<CompanionModuleDetector.Status> moduleDetector) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> endpoints() {
        CompanionModuleDetector.Status status = moduleDetector.get();
        String ciUrl = forCurrentRequest(status.activeContextualIntelligenceUrl());
        String crawlUrl = forCurrentRequest(status.activeCrawlManagerUrl());
        String codingToolsUrl = forCurrentRequest(status.activeCodingToolsUrl());
        String kourierUrl = forCurrentRequest(status.activeKourierUrl());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "harness");
        body.put("adminUrl", "");
        body.put("chatUrl", "");
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("contextualIntelligenceUrl", ciUrl != null ? ciUrl : "");
        body.put("codingToolsUrl", codingToolsUrl != null ? codingToolsUrl : "");
        body.put("kourierUrl", kourierUrl != null ? kourierUrl : "");
        body.put("stagingUrl", "");
        body.put("servingUrl", "");
        body.put("routes", status.companionRoutes());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/dependencies/{persona}")
    public ResponseEntity<Map<String, Object>> dependency(@PathVariable String persona) {
        if ("kourier".equalsIgnoreCase(persona)
                || "inbox".equalsIgnoreCase(persona)
                || "calendar".equalsIgnoreCase(persona)
                || "schedule".equalsIgnoreCase(persona)
                || "schedule-inbox".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.kourierRunning();
            boolean configured = running || status.kourierInstalled();
            String url = forCurrentRequest(status.activeKourierUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "kourier");
            body.put("configured", configured);
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            if (!running) {
                body.put("error", status.kourierInstalled()
                        ? "Kourier is installed but not running. Launch with 'kompile web --app kourier'."
                        : "Kourier is not installed. Install with 'kompile install kourier'.");
            }
            return ResponseEntity.ok(body);
        }
        if ("coding-tools".equalsIgnoreCase(persona) || "code".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.codingToolsRunning();
            boolean configured = running || status.codingToolsInstalled();
            String url = forCurrentRequest(status.activeCodingToolsUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "coding-tools");
            body.put("configured", configured);
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            if (!running) {
                body.put("error", status.codingToolsInstalled()
                        ? "Coding Tools is installed but not running. Launch with 'kompile web --app coding-tools'."
                        : "Coding Tools is not installed. Install with 'kompile install coding-tools'.");
            }
            return ResponseEntity.ok(body);
        }
        if ("crawl".equalsIgnoreCase(persona) || "crawl-manager".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.crawlManagerRunning();
            boolean configured = running || status.crawlManagerInstalled();
            String url = forCurrentRequest(status.activeCrawlManagerUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "crawl");
            body.put("configured", configured);
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            if (!running) {
                body.put("error", status.crawlManagerInstalled()
                        ? "Crawl Manager is installed but not running. Launch with 'kompile web --app crawl-manager'."
                        : "Crawl Manager is not installed. Install with 'kompile install crawl-manager'.");
            }
            return ResponseEntity.ok(body);
        }
        if ("contextual-intelligence".equalsIgnoreCase(persona)) {
            CompanionModuleDetector.Status status = moduleDetector.get();
            boolean running = status.contextualIntelligenceRunning();
            boolean configured = running || status.contextualIntelligenceInstalled();
            String url = forCurrentRequest(status.activeContextualIntelligenceUrl());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dependency", "contextual-intelligence");
            body.put("configured", configured);
            body.put("endpointUrl", url != null ? url : "");
            body.put("reachable", running);
            body.put("statusCode", running ? 200 : 0);
            if (!running) {
                body.put("error", status.contextualIntelligenceInstalled()
                        ? "Contextual Intelligence is installed but not running. Launch with 'kompile web --app contextual-intelligence'."
                        : "Contextual Intelligence is not installed. Install with 'kompile install contextual-intelligence'.");
            }
            return ResponseEntity.ok(body);
        }
        boolean isChat = "chat".equalsIgnoreCase(persona);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dependency", persona);
        body.put("configured", isChat);
        body.put("endpointUrl", "");
        body.put("reachable", isChat);
        body.put("statusCode", isChat ? 200 : 0);
        return ResponseEntity.ok(body);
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
