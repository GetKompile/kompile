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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Lightweight {@code /api/config} endpoint for the standalone Coding Tools SPA (:8084),
 * including live Web Harness discovery and 1-click on-demand launch.
 */
@RestController
@RequestMapping("/api/config")
@CrossOrigin(origins = "*")
public class CodingToolsFrontendConfigController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;
    private final Supplier<String> chatUrlSupplier;
    private final BooleanSupplier chatInstalledSupplier;
    private final Supplier<WebHarnessLauncher.LaunchResult> chatLauncher;

    @Value("${kompile.app.fallback-title:Kompile Coding Tools}")
    private String appTitle = "Kompile Coding Tools";

    @Value("${kompile.app.fallback-product-name:Kompile}")
    private String productName = "Kompile";

    @Autowired
    public CodingToolsFrontendConfigController() {
        this(
                CompanionModuleDetector::detect,
                WebHarnessLauncher::discoverLiveUrl,
                WebHarnessLauncher::isInstalled,
                () -> WebHarnessLauncher.launchIfNeeded(WebHarnessLauncher.DEFAULT_LAUNCH_TIMEOUT)
        );
    }

    CodingToolsFrontendConfigController(Supplier<CompanionModuleDetector.Status> moduleDetector) {
        this(
                moduleDetector,
                WebHarnessLauncher::discoverLiveUrl,
                WebHarnessLauncher::isInstalled,
                () -> WebHarnessLauncher.launchIfNeeded(WebHarnessLauncher.DEFAULT_LAUNCH_TIMEOUT)
        );
    }

    CodingToolsFrontendConfigController(
            Supplier<CompanionModuleDetector.Status> moduleDetector,
            Supplier<String> chatUrlSupplier,
            BooleanSupplier chatInstalledSupplier,
            Supplier<WebHarnessLauncher.LaunchResult> chatLauncher) {
        this.moduleDetector = moduleDetector != null ? moduleDetector : CompanionModuleDetector::detect;
        this.chatUrlSupplier = chatUrlSupplier != null ? chatUrlSupplier : WebHarnessLauncher::discoverLiveUrl;
        this.chatInstalledSupplier = chatInstalledSupplier != null ? chatInstalledSupplier : WebHarnessLauncher::isInstalled;
        this.chatLauncher = chatLauncher != null
                ? chatLauncher
                : () -> WebHarnessLauncher.launchIfNeeded(WebHarnessLauncher.DEFAULT_LAUNCH_TIMEOUT);
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        CompanionModuleDetector.Status status = moduleDetector.get();
        String ciUrl = forCurrentRequest(status.activeContextualIntelligenceUrl());
        String crawlUrl = forCurrentRequest(status.activeCrawlManagerUrl());
        String kourierUrl = forCurrentRequest(status.activeKourierUrl());
        String rawChatUrl = WebHarnessLauncher.normalizeBaseUrl(chatUrlSupplier.get());
        String chatUrl = forCurrentRequest(rawChatUrl);
        boolean chatInstalled = rawChatUrl != null || chatInstalledSupplier.getAsBoolean();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appTitle", appTitle);
        body.put("productName", productName);
        body.put("mode", "coding-tools");
        body.put("showLogo", true);
        body.put("ragAvailable", false);
        body.put("graphAvailable", status.contextualIntelligenceRunning());
        body.put("chatHarnessInstalled", chatInstalled);
        body.put("chatRunning", chatUrl != null);
        body.put("chatUrl", chatUrl != null ? chatUrl : "");
        body.put("chatSettingsUrl", chatUrl != null ? chatUrl + "/#/settings" : "");
        body.put("chatSourcesUrl", chatUrl != null ? chatUrl + "/#/sources" : "");
        body.put("codingToolsInstalled", true);
        body.put("codingToolsRunning", true);
        body.put("kourierInstalled", status.kourierInstalled());
        body.put("kourierRunning", status.kourierRunning());
        body.put("kourierUrl", kourierUrl != null ? kourierUrl : "");
        body.put("contextualIntelligenceInstalled", status.contextualIntelligenceInstalled());
        body.put("contextualIntelligenceRunning", status.contextualIntelligenceRunning());
        body.put("contextualIntelligenceUrl", ciUrl != null ? ciUrl : "");
        body.put("crawlManagerInstalled", status.crawlManagerInstalled());
        body.put("crawlManagerRunning", status.crawlManagerRunning());
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("localRuntimeInstalled", status.localRuntimeInstalled());
        body.put("installedModules", status.installedModules());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/launch-web-harness")
    public ResponseEntity<Map<String, Object>> launchWebHarness() {
        WebHarnessLauncher.LaunchResult result = chatLauncher.get();
        String chatUrl = result.chatUrl() != null ? forCurrentRequest(result.chatUrl()) : "";
        String chatSettingsUrl = result.chatSettingsUrl() != null ? forCurrentRequest(result.chatSettingsUrl()) : "";
        String chatSourcesUrl = result.chatSourcesUrl() != null ? forCurrentRequest(result.chatSourcesUrl()) : "";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", result.ok());
        body.put("started", result.started());
        body.put("chatRunning", result.ok());
        body.put("chatUrl", chatUrl != null ? chatUrl : "");
        body.put("chatSettingsUrl", chatSettingsUrl != null ? chatSettingsUrl : "");
        body.put("chatSourcesUrl", chatSourcesUrl != null ? chatSourcesUrl : "");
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
