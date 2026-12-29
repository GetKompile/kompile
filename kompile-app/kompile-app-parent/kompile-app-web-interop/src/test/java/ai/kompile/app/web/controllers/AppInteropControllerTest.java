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
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.junit.jupiter.api.Assertions.*;

class AppInteropControllerTest {

    @Test
    void servesUnifiedTopologyHealthAndSymmetricLaunch() {
        CompanionModuleDetector.Status status = new CompanionModuleDetector.Status(
                true, true, "http://localhost:8083", CompanionModuleDetector.Source.MANAGED_INSTANCE,
                true,
                false, false, null, CompanionModuleDetector.Source.NONE,
                true, false, null, CompanionModuleDetector.Source.NONE
        );
        AppInteropRegistry registry = new AppInteropRegistry(
                () -> status,
                () -> "http://localhost:37151",
                () -> true,
                () -> true
        );
        AppInteropController controller = new AppInteropController(
                registry,
                (app, timeout) -> app == KompileAppId.CODING_TOOLS
                        ? AppLaunchResult.running(app, "http://localhost:8084", true)
                        : AppLaunchResult.failure(app.id(), "offline"),
                "contextual-intelligence"
        );

        InteropTopology topo = controller.topology().getBody();
        assertNotNull(topo);
        assertEquals("contextual-intelligence", topo.selfAppId());
        assertTrue(topo.harnessMcpAvailable());
        assertEquals(6, topo.peers().size());

        var ctHealth = controller.health("coding-tools");
        assertEquals(HttpStatus.OK, ctHealth.getStatusCode());
        AppPeerStatus peer = (AppPeerStatus) ctHealth.getBody();
        assertNotNull(peer);
        assertTrue(peer.installed());
        assertFalse(peer.running());
        assertTrue(peer.launchable());

        var launched = controller.launch("coding-tools");
        assertEquals(HttpStatus.OK, launched.getStatusCode());
        assertNotNull(launched.getBody());
        assertTrue(launched.getBody().ok());
        assertTrue(launched.getBody().started());
        assertEquals("http://localhost:8084", launched.getBody().url());
        assertEquals("http://localhost:8084/#/diffs", launched.getBody().deepLinks().get("diffs"));

        var failed = controller.launch("crawl-manager");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failed.getStatusCode());
        assertFalse(failed.getBody().ok());

        var bad = controller.launch("nope");
        assertEquals(HttpStatus.BAD_REQUEST, bad.getStatusCode());
        assertFalse(bad.getBody().ok());
    }

    @Test
    void rewritesPeerAndLaunchUrlsRelativeToIncomingRequestHostAndScheme() {
        CompanionModuleDetector.Status status = new CompanionModuleDetector.Status(
                false, false, null, CompanionModuleDetector.Source.NONE,
                true,
                false, false, null, CompanionModuleDetector.Source.NONE,
                false, false, null, CompanionModuleDetector.Source.NONE,
                true, true, "http://localhost:8085", CompanionModuleDetector.Source.MANAGED_INSTANCE
        );
        AppInteropRegistry registry = new AppInteropRegistry(
                () -> status,
                () -> "http://localhost:8081",
                () -> true,
                () -> true
        );
        AppInteropController controller = new AppInteropController(
                registry,
                (app, timeout) -> AppLaunchResult.running(app, "http://localhost:8085", true),
                "chat-harness"
        );

        var req = new org.springframework.mock.web.MockHttpServletRequest();
        req.setScheme("https");
        req.setServerName("kompile.tailnet.ts.net");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(req));
        try {
            InteropTopology topo = controller.topology().getBody();
            assertNotNull(topo);
            AppPeerStatus kourier = topo.peer(KompileAppId.KOURIER);
            assertNotNull(kourier);
            assertEquals("https://kompile.tailnet.ts.net:8085", kourier.url());
            assertEquals("https://kompile.tailnet.ts.net:8085/#/inbox", kourier.deepLinks().get("home"));

            AppLaunchResult launched = controller.launch("kourier").getBody();
            assertNotNull(launched);
            assertEquals("https://kompile.tailnet.ts.net:8085", launched.url());
            assertEquals("https://kompile.tailnet.ts.net:8085/#/calendar", launched.deepLinks().get("calendar"));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }
}
