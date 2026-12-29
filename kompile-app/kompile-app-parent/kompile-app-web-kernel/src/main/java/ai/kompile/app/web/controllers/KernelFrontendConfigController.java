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
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
 * Frontend config endpoint for standalone apps that mount {@code kompile-app-web-kernel}
 * without {@code kompile-app-web-shared}'s {@code FrontendConfigController} (most notably
 * Contextual Intelligence on :8083).
 *
 * <p>Surfaces live companion discovery ({@code codingToolsRunning/Url},
 * {@code crawlManagerRunning/Url}, {@code localRuntimeInstalled}) and live Web Harness
 * discovery + on-demand 1-click launch ({@code POST /api/config/launch-web-harness}) so
 * Contextual Intelligence stays focused on graphs and data while keeping Chat &amp; Connections
 * one click away.</p>
 */
@RestController
@RequestMapping({"/api/config", "/api/config/frontend"})
@ConditionalOnMissingBean(name = "frontendConfigController")
public class KernelFrontendConfigController {

    private final Supplier<CompanionModuleDetector.Status> moduleDetector;
    private final Supplier<String> chatUrlSupplier;
    private final BooleanSupplier chatInstalledSupplier;
    private final Supplier<WebHarnessLauncher.LaunchResult> chatLauncher;

    @Value("${spring.application.name:kompile-app}")
    private String applicationName = "kompile-app-contextual-intelligence";

    @Value("${kompile.app.fallback-title:Kompile Contextual Intelligence}")
    private String appTitle = "Kompile Contextual Intelligence";

    @Value("${server.port:8083}")
    private int serverPort = 8083;

    @Autowired
    public KernelFrontendConfigController() {
        this(
                CompanionModuleDetector::detect,
                WebHarnessLauncher::discoverLiveUrl,
                WebHarnessLauncher::isInstalled,
                () -> WebHarnessLauncher.launchIfNeeded(WebHarnessLauncher.DEFAULT_LAUNCH_TIMEOUT)
        );
    }

    KernelFrontendConfigController(
            Supplier<CompanionModuleDetector.Status> moduleDetector,
            Supplier<String> chatUrlSupplier) {
        this(
                moduleDetector,
                chatUrlSupplier,
                () -> true,
                () -> WebHarnessLauncher.launchIfNeeded(WebHarnessLauncher.DEFAULT_LAUNCH_TIMEOUT)
        );
    }

    KernelFrontendConfigController(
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
    public ResponseEntity<Map<String, Object>> getFrontendConfig() {
        boolean isCi = applicationName != null && applicationName.contains("contextual-intelligence");
        String mode = isCi ? "contextual-intelligence" : "standalone";

        CompanionModuleDetector.Status status = safeDetect();
        String codingToolsUrl = status != null ? forCurrentRequest(status.activeCodingToolsUrl()) : null;
        String kourierUrl = status != null ? forCurrentRequest(status.activeKourierUrl()) : null;
        String crawlUrl = status != null ? forCurrentRequest(status.activeCrawlManagerUrl()) : null;
        String rawChatUrl = WebHarnessLauncher.normalizeBaseUrl(chatUrlSupplier.get());
        String chatUrl = forCurrentRequest(rawChatUrl);
        boolean chatInstalled = rawChatUrl != null || safeChatInstalled();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appTitle", appTitle);
        body.put("applicationName", applicationName);
        body.put("apiBaseUrl", "/api");
        body.put("serverPort", serverPort);
        body.put("mode", mode);
        body.put("standalone", true);
        body.put("ragAvailable", false);
        body.put("ingestAvailable", false);
        body.put("graphAvailable", true);

        body.put("chatHarnessInstalled", chatInstalled);
        body.put("chatRunning", chatUrl != null);
        body.put("chatUrl", chatUrl != null ? chatUrl : "");
        body.put("chatSettingsUrl", chatUrl != null ? chatUrl + "/#/settings" : "");
        body.put("chatSourcesUrl", chatUrl != null ? chatUrl + "/#/sources" : "");

        body.put("contextualIntelligenceInstalled", isCi || (status != null && status.contextualIntelligenceInstalled()));
        body.put("contextualIntelligenceRunning", isCi || (status != null && status.contextualIntelligenceRunning()));
        body.put("codingToolsInstalled", status != null && status.codingToolsInstalled());
        body.put("codingToolsRunning", status != null && status.codingToolsRunning());
        body.put("codingToolsUrl", codingToolsUrl != null ? codingToolsUrl : "");
        body.put("kourierInstalled", status != null && status.kourierInstalled());
        body.put("kourierRunning", status != null && status.kourierRunning());
        body.put("kourierUrl", kourierUrl != null ? kourierUrl : "");
        body.put("crawlManagerInstalled", status != null && status.crawlManagerInstalled());
        body.put("crawlManagerRunning", status != null && status.crawlManagerRunning());
        body.put("crawlUrl", crawlUrl != null ? crawlUrl : "");
        body.put("localRuntimeInstalled", status != null && status.localRuntimeInstalled());
        body.put("installedModules", status != null ? status.installedModules() : Map.of());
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

    private CompanionModuleDetector.Status safeDetect() {
        try {
            return moduleDetector.get();
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean safeChatInstalled() {
        try {
            return chatInstalledSupplier.getAsBoolean();
        } catch (Exception ignored) {
            return false;
        }
    }
}
