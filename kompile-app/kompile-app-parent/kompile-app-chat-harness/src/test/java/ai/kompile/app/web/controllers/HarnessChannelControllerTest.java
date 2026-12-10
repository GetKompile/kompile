/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.chat.harness.HarnessChatApplication;
import ai.kompile.channel.api.ChannelControlHeaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = HarnessChatApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HarnessChannelControllerTest {

    private static final String TEST_TOKEN = "harness-channel-test-token-0123456789abcdef";

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("kompile.data.dir", () -> tempDir.toString());
        registry.add("KOMPILE_CHANNEL_ADMIN_TOKEN", () -> TEST_TOKEN);
        registry.add("kompile.channels.auto-start", () -> "false");
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void exposesChannelsInSlimHarnessWithoutAdminConsole() {
        ResponseEntity<Map> config = restTemplate.getForEntity("/api/config", Map.class);
        assertEquals(HttpStatus.OK, config.getStatusCode());
        assertEquals(Boolean.TRUE, config.getBody().get("channelsAvailable"));

        // Unauthenticated without token or same-origin header -> 401
        ResponseEntity<String> unauth = restTemplate.getForEntity("/api/channel-integrations/providers", String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode());

        HttpHeaders headers = new HttpHeaders();
        headers.set(ChannelControlHeaders.TOKEN_HEADER, TEST_TOKEN);
        headers.set(ChannelControlHeaders.REQUEST_HEADER, "1");
        headers.setContentType(MediaType.APPLICATION_JSON);

        // Providers list has all 5 connectors
        ResponseEntity<List> providers = restTemplate.exchange(
                "/api/channel-integrations/providers", HttpMethod.GET, new HttpEntity<>(headers), List.class);
        assertEquals(HttpStatus.OK, providers.getStatusCode());
        assertEquals(5, providers.getBody().size());

        // Engines exposes KOMPILE_CLI
        ResponseEntity<List> engines = restTemplate.exchange(
                "/api/channel-integrations/engines", HttpMethod.GET, new HttpEntity<>(headers), List.class);
        assertEquals(HttpStatus.OK, engines.getStatusCode());
        assertEquals(1, engines.getBody().size());

        // Browser-sessions one-time code endpoint works for ChannelTool / web-login
        ResponseEntity<Map> loginCode = restTemplate.exchange(
                "/api/channel-integrations/browser-sessions", HttpMethod.POST, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, loginCode.getStatusCode());
        assertNotNull(loginCode.getBody().get("code"));

        // Unsupported REACT engine is cleanly rejected with 400
        Map<String, Object> badEngineReq = Map.of(
                "name", "bad-engine",
                "providerId", "discord",
                "engine", "REACT",
                "agentId", "coder",
                "settings", Map.of("allowAllInbound", true),
                "secrets", Map.of("botToken", "fake"),
                "enabled", false);
        ResponseEntity<Map> badEngine = restTemplate.exchange(
                "/api/channel-integrations/connections", HttpMethod.POST, new HttpEntity<>(badEngineReq, headers), Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, badEngine.getStatusCode());

        // Create (disabled) -> get -> list -> delete round-trip
        Map<String, Object> req = Map.of(
                "name", "discord-harness",
                "providerId", "discord",
                "engine", "KOMPILE_CLI",
                "agentId", "coder",
                "settings", Map.of("allowAllInbound", true, "requireMentionInGuilds", true),
                "secrets", Map.of("botToken", "fake-token-for-storage-test"),
                "enabled", false
        );
        ResponseEntity<Map> created = restTemplate.exchange(
                "/api/channel-integrations/connections", HttpMethod.POST, new HttpEntity<>(req, headers), Map.class);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        assertEquals("discord-harness", created.getBody().get("name"));
        assertEquals("DISABLED", created.getBody().get("runtimeState"));

        ResponseEntity<Map> fetched = restTemplate.exchange(
                "/api/channel-integrations/connections/discord-harness", HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertEquals(HttpStatus.OK, fetched.getStatusCode());
        assertEquals("KOMPILE_CLI", fetched.getBody().get("engine"));

        ResponseEntity<Void> deleted = restTemplate.exchange(
                "/api/channel-integrations/connections/discord-harness", HttpMethod.DELETE, new HttpEntity<>(headers), Void.class);
        assertEquals(HttpStatus.NO_CONTENT, deleted.getStatusCode());
    }
}
