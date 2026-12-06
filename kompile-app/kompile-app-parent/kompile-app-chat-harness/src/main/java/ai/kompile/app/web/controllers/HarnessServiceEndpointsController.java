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

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight {@code /api/service-endpoints} stub for the slim chat harness webapp.
 *
 * <p>Keeps all browser API calls same-origin and eliminates startup 404s from
 * {@code ServiceEndpointRouter.load()} when running standalone without
 * {@code kompile-app-web-shared}.</p>
 */
@RestController
@RequestMapping("/api/service-endpoints")
@CrossOrigin(origins = "*")
public class HarnessServiceEndpointsController {

    @GetMapping
    public ResponseEntity<Map<String, Object>> endpoints() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "harness");
        body.put("adminUrl", "");
        body.put("chatUrl", "");
        body.put("crawlUrl", "");
        body.put("stagingUrl", "");
        body.put("servingUrl", "");
        body.put("routes", Map.of());
        return ResponseEntity.ok(body);
    }

    @GetMapping("/dependencies/{persona}")
    public ResponseEntity<Map<String, Object>> dependency(@PathVariable String persona) {
        boolean isChat = "chat".equalsIgnoreCase(persona);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dependency", persona);
        body.put("configured", isChat);
        body.put("endpointUrl", "");
        body.put("reachable", isChat);
        body.put("statusCode", isChat ? 200 : 0);
        return ResponseEntity.ok(body);
    }
}
