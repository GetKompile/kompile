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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Lightweight {@code /api/config} endpoint serving branding, runtime mode, live
 * companion-module detection metadata, and 1-click companion launch for the Angular chat SPA
 * in slim harness mode.
 */
@RestController
@RequestMapping("/api/config")
@CrossOrigin(origins = "*")
public class HarnessFrontendConfigController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;
    private final BiFunction<String, Duration, WebHarnessLauncher.CompanionLaunchResult> companionLauncher;

    @Value("${kompile.app.fallback-title:Kompile Chat}")
    private String appTitle = "Kompile Chat";

    @Value("${kompile.app.fallback-product-name:Kompile}")
    private String productName = "Kompile";

    @Autowired
    public HarnessFrontendConfigController() {
        this(CompanionModuleDetector::detect, WebHarnessLauncher::launchCompanionIfNeeded);
    }

    HarnessFrontendConfigController(Supplier<CompanionModuleDetector.Status> moduleDetector) {
        this(moduleDetector, WebHarnessLauncher::launchCompanionIfNeeded);
    }

    HarnessFrontendConfigController(
            Supplier<CompanionModuleDetector.Status> moduleDetector,
            BiFunction<String, Duration, WebHarnessLauncher.CompanionLaunchResult> companionLauncher) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
        this.companionLauncher = companionLauncher != null
                ? companionLauncher
                : WebHarnessLauncher::launchCompanionIfNeeded;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        CompanionModuleDetector.Status status = moduleDetector.get();
        boolean ciInstalled = status.contextualIntelligenceInstalled();
        boolean ciRunning = status.contextualIntelligenceRunning();
        String ciUrl = forCurrentRequest(status.activeContextualIntelligenceUrl());
        boolean crawlInstalled = status.crawlManagerInstalled();
        boolean crawlRunning = status.crawlManagerRunning();
        String crawlUrl = forCurrentRequest(status.activeCrawlManagerUrl());
        boolean codingInstalled = status.codingToolsInstalled();
        boolean codingRunning = status.codingToolsRunning();
        String codingUrl = forCurrentRequest(status.activeCodingToolsUrl());
        boolean kourierInstalled = status.kourierInstalled();
        boolean kourierRunning = status.kourierRunning();
        String kourierUrl = forCurrentRequest(status.activeKourierUrl());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appTitle", appTitle);
        body.put("productName", productName);
        body.put("mode", "harness");
        body.put("showLogo", true);
        body.put("ragAvailable", false);
        body.put("graphAvailable", ciRunning);
        body.put("channelsAvailable", true);
        body.put("contextualIntelligenceInstalled", ciInstalled);
        body.put("contextualIntelligenceRunning", ciRunning);
        body.put("contextualIntelligenceUrl", ciUrl != null ? ciUrl : "");
        body.put("crawlManagerInstalled", crawlInstalled);
        body.put("crawlManagerRunning", crawlRunning);
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("codingToolsInstalled", codingInstalled);
        body.put("codingToolsRunning", codingRunning);
        body.put("codingToolsUrl", codingUrl != null ? codingUrl : "");
        body.put("kourierInstalled", kourierInstalled);
        body.put("kourierRunning", kourierRunning);
        body.put("kourierUrl", kourierUrl != null ? kourierUrl : "");
        body.put("localRuntimeInstalled", status.localRuntimeInstalled());
        body.put("installedModules", status.installedModules());
        body.put("installHint", ciRunning
                ? ""
                : (ciInstalled
                        ? "kompile web --app contextual-intelligence"
                        : "kompile install contextual-intelligence"));
        return ResponseEntity.ok(body);
    }

    /**
     * Ensures an installed companion module ({@code contextual-intelligence}, {@code coding-tools},
     * or {@code kourier}) is running on demand so the Web Harness header can launch companions in
     * one click.
     */
    @PostMapping("/launch-companion/{module}")
    public ResponseEntity<Map<String, Object>> launchCompanion(@PathVariable("module") String module) {
        String normalized = WebHarnessLauncher.normalizeCompanionModule(module);
        if (normalized == null) {
            Map<String, Object> bad = new LinkedHashMap<>();
            bad.put("ok", false);
            bad.put("started", false);
            bad.put("module", module != null ? module : "");
            bad.put("url", "");
            bad.put("error", "Unsupported companion module '" + module
                    + "'. Expected 'contextual-intelligence', 'coding-tools', or 'kourier'.");
            return ResponseEntity.badRequest().body(bad);
        }

        WebHarnessLauncher.CompanionLaunchResult result = companionLauncher.apply(
                normalized, WebHarnessLauncher.DEFAULT_COMPANION_LAUNCH_TIMEOUT);
        String resolvedUrl = result.url() != null ? forCurrentRequest(result.url()) : "";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", result.ok());
        body.put("started", result.started());
        body.put("module", normalized);
        body.put("url", resolvedUrl != null ? resolvedUrl : "");
        if (CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE.equals(normalized)) {
            body.put("contextualIntelligenceRunning", result.ok());
            body.put("contextualIntelligenceUrl", resolvedUrl != null ? resolvedUrl : "");
        } else if (CompanionModuleDetector.CODING_TOOLS_MODULE.equals(normalized)) {
            body.put("codingToolsRunning", result.ok());
            body.put("codingToolsUrl", resolvedUrl != null ? resolvedUrl : "");
        } else if (CompanionModuleDetector.KOURIER_MODULE.equals(normalized)) {
            body.put("kourierRunning", result.ok());
            body.put("kourierUrl", resolvedUrl != null ? resolvedUrl : "");
        }
        if (result.error() != null && !result.error().isBlank()) {
            body.put("error", result.error());
        }
        return result.ok()
                ? ResponseEntity.ok(body)
                : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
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
