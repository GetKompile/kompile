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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Lightweight {@code /api/config} endpoint serving branding, runtime mode, and live
 * companion-module detection metadata for the Angular chat SPA in slim harness mode.
 */
@RestController
@RequestMapping("/api/config")
@CrossOrigin(origins = "*")
public class HarnessFrontendConfigController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;

    @Value("${kompile.app.fallback-title:Kompile Chat}")
    private String appTitle = "Kompile Chat";

    @Value("${kompile.app.fallback-product-name:Kompile}")
    private String productName = "Kompile";

    @Autowired
    public HarnessFrontendConfigController() {
        this(CompanionModuleDetector::detect);
    }

    HarnessFrontendConfigController(Supplier<CompanionModuleDetector.Status> moduleDetector) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        CompanionModuleDetector.Status status = moduleDetector.get();
        boolean ciInstalled = status.contextualIntelligenceInstalled();
        boolean ciRunning = status.contextualIntelligenceRunning();
        String ciUrl = status.activeContextualIntelligenceUrl();
        boolean crawlInstalled = status.crawlManagerInstalled();
        boolean crawlRunning = status.crawlManagerRunning();
        String crawlUrl = status.activeCrawlManagerUrl();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appTitle", appTitle);
        body.put("productName", productName);
        body.put("mode", "harness");
        body.put("showLogo", true);
        body.put("ragAvailable", false);
        body.put("graphAvailable", ciRunning);
        body.put("contextualIntelligenceInstalled", ciInstalled);
        body.put("contextualIntelligenceRunning", ciRunning);
        body.put("contextualIntelligenceUrl", ciUrl != null ? ciUrl : "");
        body.put("crawlManagerInstalled", crawlInstalled);
        body.put("crawlManagerRunning", crawlRunning);
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("localRuntimeInstalled", status.localRuntimeInstalled());
        body.put("installedModules", status.installedModules());
        body.put("installHint", ciRunning
                ? ""
                : (ciInstalled
                        ? "kompile web --app contextual-intelligence"
                        : "kompile install contextual-intelligence"));
        return ResponseEntity.ok(body);
    }
}
