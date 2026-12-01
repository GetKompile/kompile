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

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight {@code /api/config} endpoint serving branding and mode metadata
 * for the Angular chat SPA in slim harness mode.
 */
@RestController
@RequestMapping("/api/config")
@CrossOrigin(origins = "*")
public class HarnessFrontendConfigController {

    @Value("${kompile.app.fallback-title:Kompile Chat}")
    private String appTitle;

    @Value("${kompile.app.fallback-product-name:Kompile}")
    private String productName;

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appTitle", appTitle);
        body.put("productName", productName);
        body.put("mode", "harness");
        body.put("showLogo", true);
        body.put("ragAvailable", false);
        body.put("graphAvailable", false);
        body.put("installHint", "kompile install chat");
        return ResponseEntity.ok(body);
    }
}
