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
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HarnessModuleDetectionControllersTest {

    @Test
    void configAndEndpointsReflectAbsentInstalledAndRunningContextualIntelligence() {
        var absent = new CompanionModuleDetector.Status(
                false, false, null, CompanionModuleDetector.Source.NONE, false);
        var configAbsent = new HarnessFrontendConfigController(() -> absent).getConfig().getBody();
        assertNotNull(configAbsent);
        assertEquals(Boolean.FALSE, configAbsent.get("graphAvailable"));
        assertEquals(Boolean.FALSE, configAbsent.get("contextualIntelligenceInstalled"));
        assertEquals(Boolean.FALSE, configAbsent.get("contextualIntelligenceRunning"));
        assertEquals("", configAbsent.get("contextualIntelligenceUrl"));
        assertEquals("kompile install contextual-intelligence", configAbsent.get("installHint"));

        var endpointsAbsent = new HarnessServiceEndpointsController(() -> absent).endpoints().getBody();
        assertNotNull(endpointsAbsent);
        assertEquals("", endpointsAbsent.get("contextualIntelligenceUrl"));
        assertTrue(((Map<?, ?>) endpointsAbsent.get("routes")).isEmpty());

        var installedStopped = new CompanionModuleDetector.Status(
                true, false, null, CompanionModuleDetector.Source.NONE, true);
        var configStopped = new HarnessFrontendConfigController(() -> installedStopped).getConfig().getBody();
        assertNotNull(configStopped);
        assertEquals(Boolean.FALSE, configStopped.get("graphAvailable"));
        assertEquals(Boolean.TRUE, configStopped.get("contextualIntelligenceInstalled"));
        assertEquals("kompile web --app contextual-intelligence", configStopped.get("installHint"));

        var depStopped = new HarnessServiceEndpointsController(() -> installedStopped)
                .dependency("contextual-intelligence").getBody();
        assertNotNull(depStopped);
        assertEquals(Boolean.TRUE, depStopped.get("configured"));
        assertEquals(Boolean.FALSE, depStopped.get("reachable"));
        assertEquals(0, depStopped.get("statusCode"));

        var running = new CompanionModuleDetector.Status(
                true, true, "http://localhost:8083", CompanionModuleDetector.Source.MANAGED_INSTANCE, true);
        var configRunning = new HarnessFrontendConfigController(() -> running).getConfig().getBody();
        assertNotNull(configRunning);
        assertEquals(Boolean.TRUE, configRunning.get("graphAvailable"));
        assertEquals(Boolean.TRUE, configRunning.get("contextualIntelligenceRunning"));
        assertEquals("http://localhost:8083", configRunning.get("contextualIntelligenceUrl"));
        assertEquals("", configRunning.get("installHint"));

        var endpointsRunning = new HarnessServiceEndpointsController(() -> running).endpoints().getBody();
        assertNotNull(endpointsRunning);
        assertEquals("http://localhost:8083", endpointsRunning.get("contextualIntelligenceUrl"));
        Map<?, ?> routes = (Map<?, ?>) endpointsRunning.get("routes");
        assertEquals("contextual-intelligence", routes.get("/api/graph"));
        assertEquals("contextual-intelligence", routes.get("/api/explain"));
        assertEquals("contextual-intelligence", routes.get("/api/graph-ontology"));

        var depRunning = new HarnessServiceEndpointsController(() -> running)
                .dependency("contextual-intelligence").getBody();
        assertNotNull(depRunning);
        assertEquals(Boolean.TRUE, depRunning.get("configured"));
        assertEquals(Boolean.TRUE, depRunning.get("reachable"));
        assertEquals(200, depRunning.get("statusCode"));
        assertEquals("http://localhost:8083", depRunning.get("endpointUrl"));
    }

    @Test
    void launchCompanionEndpointStartsSupportedModulesAndRejectsUnknown() {
        var installedStopped = new CompanionModuleDetector.Status(
                true, false, null, CompanionModuleDetector.Source.NONE, true);
        var controller = new HarnessFrontendConfigController(
                () -> installedStopped,
                (module, timeout) -> CompanionModuleDetector.CONTEXTUAL_INTELLIGENCE_MODULE.equals(module)
                        ? WebHarnessLauncher.CompanionLaunchResult.running(module, "http://localhost:8083", true)
                        : WebHarnessLauncher.CompanionLaunchResult.failure(module, "not installed"));

        var ciResp = controller.launchCompanion("contextual-intelligence");
        assertEquals(HttpStatus.OK, ciResp.getStatusCode());
        assertNotNull(ciResp.getBody());
        assertEquals(Boolean.TRUE, ciResp.getBody().get("ok"));
        assertEquals(Boolean.TRUE, ciResp.getBody().get("started"));
        assertEquals("http://localhost:8083", ciResp.getBody().get("url"));
        assertEquals("http://localhost:8083", ciResp.getBody().get("contextualIntelligenceUrl"));

        var ctResp = controller.launchCompanion("coding-tools");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, ctResp.getStatusCode());
        assertNotNull(ctResp.getBody());
        assertEquals(Boolean.FALSE, ctResp.getBody().get("ok"));
        assertEquals("not installed", ctResp.getBody().get("error"));

        var badResp = controller.launchCompanion("unknown-module");
        assertEquals(HttpStatus.BAD_REQUEST, badResp.getStatusCode());
        assertNotNull(badResp.getBody());
        assertEquals(Boolean.FALSE, badResp.getBody().get("ok"));
    }

    @Test
    void configEndpointsAndLaunchSupportKourierAndRewriteLoopbackUrlsForRemoteRequests() {
        var withKourier = new CompanionModuleDetector.Status(
                false, false, null, CompanionModuleDetector.Source.NONE,
                true,
                false, false, null, CompanionModuleDetector.Source.NONE,
                false, false, null, CompanionModuleDetector.Source.NONE,
                true, true, "http://localhost:8085", CompanionModuleDetector.Source.MANAGED_INSTANCE);

        var config = new HarnessFrontendConfigController(() -> withKourier).getConfig().getBody();
        assertNotNull(config);
        assertEquals(Boolean.TRUE, config.get("kourierInstalled"));
        assertEquals(Boolean.TRUE, config.get("kourierRunning"));
        assertEquals("http://localhost:8085", config.get("kourierUrl"));

        var endpoints = new HarnessServiceEndpointsController(() -> withKourier).endpoints().getBody();
        assertNotNull(endpoints);
        assertEquals("http://localhost:8085", endpoints.get("kourierUrl"));
        Map<?, ?> routes = (Map<?, ?>) endpoints.get("routes");
        assertEquals("kourier", routes.get("/api/kourier"));

        var dep = new HarnessServiceEndpointsController(() -> withKourier).dependency("kourier").getBody();
        assertNotNull(dep);
        assertEquals("kourier", dep.get("dependency"));
        assertEquals(Boolean.TRUE, dep.get("configured"));
        assertEquals(Boolean.TRUE, dep.get("reachable"));
        assertEquals(200, dep.get("statusCode"));
        assertEquals("http://localhost:8085", dep.get("endpointUrl"));

        var launcher = new HarnessFrontendConfigController(
                () -> withKourier,
                (module, timeout) -> WebHarnessLauncher.CompanionLaunchResult.running(module, "http://localhost:8085", true));
        var req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setScheme("https");
        req.setServerName("kompile.example.ts.net");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
        try {
            var launchResp = launcher.launchCompanion("kourier");
            assertEquals(HttpStatus.OK, launchResp.getStatusCode());
            assertNotNull(launchResp.getBody());
            assertEquals("https://kompile.example.ts.net:8085", launchResp.getBody().get("url"));
            assertEquals("https://kompile.example.ts.net:8085", launchResp.getBody().get("kourierUrl"));
            assertEquals(Boolean.TRUE, launchResp.getBody().get("kourierRunning"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }
}
