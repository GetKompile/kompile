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

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Minimal readiness endpoint for standalone apps that mount {@code kompile-app-web-kernel}
 * without the full {@code kompile-app-web-shared} staging/ingest setup wizard.
 * Backs off automatically whenever {@code SetupStatusController} is on the classpath.
 */
@RestController
@RequestMapping("/api/setup")
@ConditionalOnMissingBean(name = "setupStatusController")
public class KernelSetupStatusController {

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("setupComplete", true);
        body.put("status", "READY");
        body.put("ready", true);
        body.put("mode", "standalone");
        return ResponseEntity.ok(body);
    }
}
