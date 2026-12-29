/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.staging.web;

import ai.kompile.cli.common.interop.AppInteropRegistry;
import ai.kompile.cli.common.interop.AppInteropRegistry.AppLaunchResult;
import ai.kompile.cli.common.interop.AppInteropRegistry.AppPeerStatus;
import ai.kompile.cli.common.interop.AppInteropRegistry.InteropTopology;
import ai.kompile.cli.common.interop.KompileAppId;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.staging.config.StagingRequestSecurityFilter;
import ai.kompile.staging.config.StagingSecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class StagingInteropControllerTest {

    @Test
    void exposesUnifiedTopologyHealthAndSymmetricLaunch() {
        CompanionModuleDetector.Status status = new CompanionModuleDetector.Status(
                true, true, "http://localhost:8083", CompanionModuleDetector.Source.MANAGED_INSTANCE,
                true,
                false, false, null, CompanionModuleDetector.Source.NONE,
                true, true, "http://localhost:8084", CompanionModuleDetector.Source.LOCAL_PROBE
        );
        AppInteropRegistry registry = new AppInteropRegistry(
                () -> status,
                () -> null,
                () -> true,
                () -> true,
                () -> true,
                () -> "http://localhost:8090"
        );
        StagingInteropController controller = new StagingInteropController(
                registry,
                (app, timeout) -> app == KompileAppId.CHAT_HARNESS
                        ? AppLaunchResult.running(app, "http://localhost:37151", true)
                        : AppLaunchResult.failure(app.id(), "not installed")
        );

        InteropTopology topo = controller.topology().getBody();
        assertNotNull(topo);
        assertEquals("model-staging", topo.selfAppId());
        assertEquals(6, topo.peers().size());
        assertNotNull(topo.peer(KompileAppId.KOURIER));

        AppPeerStatus self = topo.peer(KompileAppId.MODEL_STAGING);
        assertNotNull(self);
        assertTrue(self.self());
        assertTrue(self.running());

        AppPeerStatus ci = topo.peer(KompileAppId.CONTEXTUAL_INTELLIGENCE);
        assertNotNull(ci);
        assertTrue(ci.running());
        assertEquals("http://localhost:8083", ci.url());

        var chatHealth = controller.health("chat-harness");
        assertEquals(HttpStatus.OK, chatHealth.getStatusCode());
        AppPeerStatus chatPeer = (AppPeerStatus) chatHealth.getBody();
        assertNotNull(chatPeer);
        assertTrue(chatPeer.launchable());

        var launched = controller.launch("chat-harness");
        assertEquals(HttpStatus.OK, launched.getStatusCode());
        assertNotNull(launched.getBody());
        assertTrue(launched.getBody().ok());
        assertEquals("http://localhost:37151", launched.getBody().url());

        var failed = controller.launch("crawl-manager");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failed.getStatusCode());

        var unknown = controller.launch("bogus");
        assertEquals(HttpStatus.BAD_REQUEST, unknown.getStatusCode());
    }

    @Test
    void securityFilterProtectsInteropMutationsWhileAllowingLoopbackReads() throws Exception {
        StagingSecurityProperties props = new StagingSecurityProperties("127.0.0.1");
        props.afterPropertiesSet();
        StagingRequestSecurityFilter filter = new StagingRequestSecurityFilter(props);

        // Loopback GET /api/interop/topology is allowed without mutation header
        MockHttpServletRequest getReq = new MockHttpServletRequest("GET", "/api/interop/topology");
        getReq.setServerName("127.0.0.1");
        getReq.setServerPort(8090);
        MockHttpServletResponse getRes = new MockHttpServletResponse();
        MockFilterChain getChain = new MockFilterChain();
        filter.doFilter(getReq, getRes, getChain);
        assertEquals(200, getRes.getStatus());
        assertNotNull(getChain.getRequest());

        // POST /api/interop/apps/chat-harness/launch without X-Kompile-Staging-Request is rejected (403)
        MockHttpServletRequest badPost = new MockHttpServletRequest("POST", "/api/interop/apps/chat-harness/launch");
        badPost.setServerName("127.0.0.1");
        badPost.setServerPort(8090);
        MockHttpServletResponse badRes = new MockHttpServletResponse();
        MockFilterChain badChain = new MockFilterChain();
        filter.doFilter(badPost, badRes, badChain);
        assertEquals(403, badRes.getStatus());
        assertNull(badChain.getRequest());

        // POST with X-Kompile-Staging-Request: 1 passes filter cleanly
        MockHttpServletRequest okPost = new MockHttpServletRequest("POST", "/api/interop/apps/chat-harness/launch");
        okPost.setServerName("127.0.0.1");
        okPost.setServerPort(8090);
        okPost.addHeader(StagingRequestSecurityFilter.REQUEST_HEADER, "1");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(okPost, okRes, okChain);
        assertEquals(200, okRes.getStatus());
        assertNotNull(okChain.getRequest());
    }
}
