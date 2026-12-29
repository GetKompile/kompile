/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.interop;

import ai.kompile.cli.common.routing.CompanionModuleDetector;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AppInteropRegistryTest {

    @Test
    void resolvesCanonicalIdsAliasesAndSpringApplicationNames() {
        assertEquals(KompileAppId.CHAT_HARNESS, KompileAppId.fromString("chat-harness"));
        assertEquals(KompileAppId.CHAT_HARNESS, KompileAppId.fromString("chat"));
        assertEquals(KompileAppId.CHAT_HARNESS, KompileAppId.fromString("kompile-app-chat"));
        assertEquals(KompileAppId.CONTEXTUAL_INTELLIGENCE, KompileAppId.fromString("contextual-intelligence"));
        assertEquals(KompileAppId.CONTEXTUAL_INTELLIGENCE, KompileAppId.fromString("graphs"));
        assertEquals(KompileAppId.CONTEXTUAL_INTELLIGENCE, KompileAppId.fromString("kompile-app-contextual-intelligence"));
        assertEquals(KompileAppId.CODING_TOOLS, KompileAppId.fromString("coding-tools"));
        assertEquals(KompileAppId.CODING_TOOLS, KompileAppId.fromString("code"));
        assertEquals(KompileAppId.CODING_TOOLS, KompileAppId.fromString("kompile-app-coding-tools"));
        assertEquals(KompileAppId.KOURIER, KompileAppId.fromString("kourier"));
        assertEquals(KompileAppId.KOURIER, KompileAppId.fromString("inbox"));
        assertEquals(KompileAppId.KOURIER, KompileAppId.fromString("kompile-app-kourier"));
        assertEquals(KompileAppId.CRAWL_MANAGER, KompileAppId.fromString("crawl-manager"));
        assertEquals(KompileAppId.MODEL_STAGING, KompileAppId.fromString("model-staging"));
        assertEquals(KompileAppId.MODEL_STAGING, KompileAppId.fromString("kompile-model-staging"));
        assertEquals(KompileAppId.MODEL_STAGING, KompileAppId.fromString("staging"));
        assertNull(KompileAppId.fromString("unknown-surface"));

        Map<String, String> stagingLinks = KompileAppId.MODEL_STAGING.resolveDeepLinks("http://localhost:8090/");
        assertEquals("http://localhost:8090/dashboard", stagingLinks.get("home"));
        assertEquals("http://localhost:8090/catalog", stagingLinks.get("catalog"));
        assertEquals("http://localhost:8090/registry", stagingLinks.get("registry"));
        assertEquals("http://localhost:8090/connections", stagingLinks.get("connections"));
    }

    @Test
    void buildsUnifiedTopologyAndLegacyConfigAndEndpointPayloads() {
        CompanionModuleDetector.Status status = new CompanionModuleDetector.Status(
                true, true, "http://localhost:8083/", CompanionModuleDetector.Source.MANAGED_INSTANCE,
                true,
                true, false, null, CompanionModuleDetector.Source.NONE,
                true, false, null, CompanionModuleDetector.Source.NONE
        );

        AppInteropRegistry registry = new AppInteropRegistry(
                () -> status,
                () -> "http://localhost:37151/",
                () -> true,
                () -> true,
                () -> true,
                () -> "http://localhost:8090/"
        );

        AppInteropRegistry.InteropTopology topology = registry.discoverTopology(KompileAppId.CONTEXTUAL_INTELLIGENCE);
        assertEquals("contextual-intelligence", topology.selfAppId());
        assertTrue(topology.harnessMcpAvailable());
        assertEquals(6, topology.peers().size());
        AppInteropRegistry.AppPeerStatus kourier = topology.peer(KompileAppId.KOURIER);
        assertNotNull(kourier);
        assertFalse(kourier.running());

        AppInteropRegistry.AppPeerStatus staging = topology.peer(KompileAppId.MODEL_STAGING);
        assertNotNull(staging);
        assertFalse(staging.self());
        assertTrue(staging.installed());
        assertTrue(staging.running());
        assertEquals("http://localhost:8090", staging.url());
        assertEquals("http://localhost:8090/catalog", staging.deepLinks().get("catalog"));

        AppInteropRegistry.AppPeerStatus chat = topology.peer(KompileAppId.CHAT_HARNESS);
        assertNotNull(chat);
        assertFalse(chat.self());
        assertTrue(chat.running());
        assertFalse(chat.launchable());
        assertEquals("http://localhost:37151", chat.url());
        assertEquals("http://localhost:37151/#/settings", chat.deepLinks().get("settings"));

        AppInteropRegistry.AppPeerStatus ci = topology.peer(KompileAppId.CONTEXTUAL_INTELLIGENCE);
        assertNotNull(ci);
        assertTrue(ci.self());
        assertTrue(ci.running());
        assertFalse(ci.launchable());

        AppInteropRegistry.AppPeerStatus ct = topology.peer(KompileAppId.CODING_TOOLS);
        assertNotNull(ct);
        assertTrue(ct.installed());
        assertFalse(ct.running());
        assertTrue(ct.launchable());
        assertEquals("kompile web --app coding-tools", ct.installHint());

        Map<String, Object> configFields = AppInteropRegistry.buildConfigInteropFields(topology);
        assertEquals(Boolean.TRUE, configFields.get("chatRunning"));
        assertEquals("http://localhost:37151", configFields.get("chatUrl"));
        assertEquals("http://localhost:37151/#/settings", configFields.get("chatSettingsUrl"));
        assertEquals(Boolean.TRUE, configFields.get("codingToolsInstalled"));
        assertEquals(Boolean.FALSE, configFields.get("codingToolsRunning"));
        assertEquals(Boolean.TRUE, configFields.get("modelStagingInstalled"));
        assertEquals(Boolean.TRUE, configFields.get("modelStagingRunning"));
        assertEquals("http://localhost:8090", configFields.get("modelStagingUrl"));

        Map<String, Object> endpoints = AppInteropRegistry.buildServiceEndpointsPayload(topology);
        assertEquals("http://localhost:37151", endpoints.get("chatUrl"));
        assertEquals("", endpoints.get("contextualIntelligenceUrl"));
        assertEquals("", endpoints.get("codingToolsUrl"));
        assertEquals("http://localhost:8090", endpoints.get("stagingUrl"));

        // Non-localhost and HTTPS requests must receive request-relative host URLs, never hardcoded localhost.
        AppInteropRegistry.InteropTopology lanTopo = topology.forRequest("http", "192.168.1.42");
        assertEquals("http://192.168.1.42:37151", lanTopo.peer(KompileAppId.CHAT_HARNESS).url());
        assertEquals("http://192.168.1.42:37151/#/settings",
                lanTopo.peer(KompileAppId.CHAT_HARNESS).deepLinks().get("settings"));
        assertEquals("http://192.168.1.42:8090/catalog",
                lanTopo.peer(KompileAppId.MODEL_STAGING).deepLinks().get("catalog"));

        AppInteropRegistry.AppLaunchResult tlsLaunch = AppInteropRegistry.AppLaunchResult
                .running(KompileAppId.KOURIER, "http://localhost:8085", true)
                .forRequest("https", "kompile.tail123.ts.net");
        assertEquals("https://kompile.tail123.ts.net:8085", tlsLaunch.url());
        assertEquals("https://kompile.tail123.ts.net:8085/#/inbox", tlsLaunch.deepLinks().get("inbox"));
    }
}
