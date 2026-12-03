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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Readiness probe for the slim chat harness webapp ({@code GET /api/setup/status}).
 */
@RestController
@RequestMapping("/api/setup")
@CrossOrigin(origins = "*")
public class HarnessSetupStatusController {

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("setupComplete", true);
        body.put("mode", "harness");
        body.put("chatHarness", true);
        body.put("localRuntimeInstalled", false);
        body.put("localRuntimeInstallHint", "kompile install local-runtime");
        return ResponseEntity.ok(body);
    }
}
