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

import ai.kompile.cli.common.interop.AppInteropRegistry;
import ai.kompile.cli.common.interop.AppInteropRegistry.AppLaunchResult;
import ai.kompile.cli.common.interop.AppInteropRegistry.AppPeerStatus;
import ai.kompile.cli.common.interop.AppInteropRegistry.InteropTopology;
import ai.kompile.cli.common.interop.KompileAppId;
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
import java.util.Map;
import java.util.function.BiFunction;

/**
 * Unified {@code /api/interop} controller mounted across the Web Harness and every
 * standalone Kompile sub-application. Exposes one canonical topology snapshot, live
 * peer health, and symmetric on-demand launching for all Kompile surfaces.
 */
@RestController
@RequestMapping("/api/interop")
@CrossOrigin(origins = "*")
public class AppInteropController {

    private final AppInteropRegistry registry;
    private final BiFunction<KompileAppId, Duration, AppLaunchResult> launcher;

    @Value("${kompile.interop.app-id:}")
    private String configuredAppId = "";

    @Value("${spring.application.name:}")
    private String applicationName = "";

    @Autowired
    public AppInteropController() {
        this(new AppInteropRegistry(), null);
    }

    AppInteropController(
            AppInteropRegistry registry,
            BiFunction<KompileAppId, Duration, AppLaunchResult> launcher) {
        this.registry = registry != null ? registry : new AppInteropRegistry();
        this.launcher = launcher != null ? launcher : this.registry::launch;
    }

    AppInteropController(
            AppInteropRegistry registry,
            BiFunction<KompileAppId, Duration, AppLaunchResult> launcher,
            String selfAppId) {
        this(registry, launcher);
        this.configuredAppId = selfAppId != null ? selfAppId : "";
    }

    @GetMapping("/topology")
    public ResponseEntity<InteropTopology> topology() {
        HttpServletRequest req = currentRequest();
        InteropTopology topo = registry.discoverTopology(resolveSelf());
        if (req != null) {
            topo = topo.forRequest(req.getScheme(), req.getServerName());
        }
        return ResponseEntity.ok(topo);
    }

    @GetMapping("/apps/{appId}/health")
    public ResponseEntity<?> health(@PathVariable("appId") String appId) {
        KompileAppId target = KompileAppId.fromString(appId);
        if (target == null) {
            return ResponseEntity.badRequest().body(Map.of(
                    "ok", false,
                    "error", "Unknown Kompile app '" + appId + "'."
            ));
        }
        AppPeerStatus peer = registry.discoverPeer(resolveSelf(), target);
        HttpServletRequest req = currentRequest();
        if (peer != null && req != null) {
            peer = peer.forRequest(req.getScheme(), req.getServerName());
        }
        return ResponseEntity.ok(peer);
    }

    @PostMapping("/apps/{appId}/launch")
    public ResponseEntity<AppLaunchResult> launch(@PathVariable("appId") String appId) {
        KompileAppId target = KompileAppId.fromString(appId);
        if (target == null) {
            return ResponseEntity.badRequest().body(AppLaunchResult.failure(
                    appId,
                    "Unknown Kompile app '" + appId
                            + "'. Expected one of: chat-harness, contextual-intelligence, coding-tools, kourier, crawl-manager, model-staging."));
        }
        AppLaunchResult result = launcher.apply(target, AppInteropRegistry.DEFAULT_LAUNCH_TIMEOUT);
        HttpServletRequest req = currentRequest();
        if (result != null && req != null) {
            result = result.forRequest(req.getScheme(), req.getServerName());
        }
        return result.ok()
                ? ResponseEntity.ok(result)
                : ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(result);
    }

    private static HttpServletRequest currentRequest() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        return attrs instanceof ServletRequestAttributes sra ? sra.getRequest() : null;
    }

    private KompileAppId resolveSelf() {
        KompileAppId explicit = KompileAppId.fromString(configuredAppId);
        if (explicit != null) {
            return explicit;
        }
        return KompileAppId.fromString(applicationName);
    }
}
