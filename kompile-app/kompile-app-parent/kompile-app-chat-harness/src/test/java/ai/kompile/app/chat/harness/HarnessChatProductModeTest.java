/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.chat.harness;

import ai.kompile.cli.common.ProductChatPolicy;
import ai.kompile.cli.common.WebChatContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that the slim {@code kompile-app-chat-harness} webapp serves vertical product
 * chat metadata, {@code .web} map panel assets, and declarative hex/tactical domain proxy
 * routes end-to-end when {@code kompile.chat.product.profile} is configured.
 */
@SpringBootTest(
        classes = HarnessChatApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "server.address=127.0.0.1")
class HarnessChatProductModeTest {

    private static Path tempRoot;
    private static String previousProfile;
    private static String previousWorkDir;

    @DynamicPropertySource
    static void registerProductProfile(DynamicPropertyRegistry registry) throws IOException {
        previousProfile = System.getProperty(ProductChatPolicy.PROPERTY);
        previousWorkDir = System.getProperty(WebChatContext.WORKING_DIRECTORY);

        tempRoot = Files.createTempDirectory("kompile-harness-product-test-");
        Path workspace = Files.createDirectories(tempRoot.resolve("workspace"));
        Path artifact = Files.createDirectories(tempRoot.resolve("artifact"));
        Path webDir = Files.createDirectories(artifact.resolve(".web"));
        Path rolesDir = Files.createDirectories(artifact.resolve(".kompile/roles"));

        Files.writeString(rolesDir.resolve("elthoria-gm.md"), "# Elthoria GM role\n");
        Files.writeString(artifact.resolve("product-mcp.json"), "{\"mcpServers\":{\"elthoria\":{\"command\":\"echo\"}}}\n");
        Files.writeString(webDir.resolve("index.html"),
                "<!doctype html><html><body><elthoria-tactical-board-view></elthoria-tactical-board-view>"
                        + "<elthoria-hex-board></elthoria-hex-board></body></html>");
        Files.writeString(webDir.resolve("main.js"), "console.log('elthoria-play-panels');");
        Files.writeString(webDir.resolve("styles.css"), "body{margin:0}");

        Path policyFile = artifact.resolve("product-chat-policy.json");
        Files.writeString(policyFile, """
                {
                  "schemaVersion": "kompile.product-chat-policy.v1",
                  "id": "elthoria-play",
                  "title": "Elthoria",
                  "role": "elthoria-gm",
                  "roleFile": ".kompile/roles/elthoria-gm.md",
                  "mcpConfigFile": "product-mcp.json",
                  "assetsDirectory": ".web",
                  "nativeTools": ["mcp_tool_search", "mcp_tool_call"],
                  "mcpServers": ["elthoria"],
                  "readCapabilities": {
                    "connection": "mcp__elthoria__get_play_connection",
                    "dashboard": "mcp__elthoria__get_play_dashboard"
                  },
                  "domainProxy": {
                    "runtimeHeader": "X-Elthoria-Runtime-Id",
                    "connectionSchema": "elthoria.play-connection.v1",
                    "routes": [
                      { "path": "/api/tactical-boards/{savedGridId}", "methods": ["GET"], "queryParams": ["campaignId"] },
                      { "path": "/api/tactical-boards/{savedGridId}/commands", "methods": ["POST"] },
                      { "path": "/api/hex-boards/{mapId}", "methods": ["GET"], "queryParams": ["campaignId"] },
                      { "path": "/api/hex-boards/{mapId}/commands", "methods": ["POST"] }
                    ]
                  },
                  "ui": {
                    "subtitle": "trusted-local GM play",
                    "panelProtocol": "elthoria.play-panels.v1",
                    "panelTitle": "Elthoria board and reasoning",
                    "scopeFields": [
                      { "key": "campaignId", "label": "Campaign ID", "type": "number" },
                      { "key": "savedGridId", "label": "Saved grid ID", "type": "number" },
                      { "key": "mapId", "label": "Map ID", "type": "number" }
                    ]
                  },
                  "idleTimeoutSeconds": 1800,
                  "turnTimeoutSeconds": 300
                }
                """);

        System.setProperty(ProductChatPolicy.PROPERTY, policyFile.toRealPath().toString());
        System.setProperty(WebChatContext.WORKING_DIRECTORY, workspace.toRealPath().toString());
    }

    @AfterAll
    static void restoreProperties() {
        if (previousProfile == null) System.clearProperty(ProductChatPolicy.PROPERTY);
        else System.setProperty(ProductChatPolicy.PROPERTY, previousProfile);
        if (previousWorkDir == null) System.clearProperty(WebChatContext.WORKING_DIRECTORY);
        else System.setProperty(WebChatContext.WORKING_DIRECTORY, previousWorkDir);
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void servesProductMetadataMapPanelAssetsHealthAndDeclarativeHexBoardFilterPassThrough() {
        ResponseEntity<Map> health = restTemplate.getForEntity("/api/agents/chat/health", Map.class);
        assertEquals(HttpStatus.OK, health.getStatusCode());
        assertEquals("product-chat", health.getBody().get("service"));

        ResponseEntity<Map> product = restTemplate.getForEntity("/api/agents/chat/product", Map.class);
        assertEquals(HttpStatus.OK, product.getStatusCode());
        assertEquals(Boolean.TRUE, product.getBody().get("enabled"));
        assertEquals("elthoria-play", product.getBody().get("productId"));
        assertEquals("/api/agents/chat/product/assets/index.html", product.getBody().get("panelsUrl"));
        Map<?, ?> ui = assertInstanceOf(Map.class, product.getBody().get("ui"));
        List<?> scopeFields = assertInstanceOf(List.class, ui.get("scopeFields"));
        assertTrue(scopeFields.toString().contains("mapId"), "scopeFields must expose mapId for Hex Board");

        ResponseEntity<String> indexHtml = restTemplate.getForEntity("/api/agents/chat/product/assets/index.html", String.class);
        assertEquals(HttpStatus.OK, indexHtml.getStatusCode());
        assertNotNull(indexHtml.getBody());
        assertTrue(indexHtml.getBody().contains("elthoria-tactical-board-view"));
        assertTrue(indexHtml.getBody().contains("elthoria-hex-board"));

        ResponseEntity<String> mainJs = restTemplate.getForEntity("/api/agents/chat/product/assets/main.js", String.class);
        assertEquals(HttpStatus.OK, mainJs.getStatusCode());
        assertTrue(mainJs.getBody().contains("elthoria-play-panels"));

        // Declarative hex board route must pass ProductChatHttpFilter and reach the proxy controller
        // (returning 409 because no worker session is open yet, NOT 404 from the filter).
        String runtimeId = "12345678-1234-1234-1234-123456789abc";
        ResponseEntity<String> hexGet = restTemplate.getForEntity(
                "/api/agents/chat/product/domain/" + runtimeId + "/api/hex-boards/11?campaignId=7",
                String.class);
        assertNotEquals(HttpStatus.NOT_FOUND, hexGet.getStatusCode(),
                "Declared /api/hex-boards/{mapId} route must not be 404-blocked by ProductChatHttpFilter");

        HttpHeaders jsonHeaders = new HttpHeaders();
        jsonHeaders.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> hexPost = restTemplate.postForEntity(
                "/api/agents/chat/product/domain/" + runtimeId + "/api/hex-boards/11/commands",
                new HttpEntity<>("{\"commandType\":\"set_terrain\"}", jsonHeaders),
                String.class);
        assertNotEquals(HttpStatus.NOT_FOUND, hexPost.getStatusCode(),
                "Declared /api/hex-boards/{mapId}/commands route must not be 404-blocked by ProductChatHttpFilter");

        // Browser Provider Accounts & Sign-In status route must pass ProductChatHttpFilter
        // and reach HarnessAuthController (never 404-blocked by the filter).
        ResponseEntity<String> authStatus = restTemplate.getForEntity("/api/agents/chat/auth/status", String.class);
        assertNotEquals(HttpStatus.NOT_FOUND, authStatus.getStatusCode(),
                "GET /api/agents/chat/auth/status must be reachable in product mode for UI sign-in");

        // Undeclared domain route stays fail-closed with 404.
        ResponseEntity<String> undeclared = restTemplate.getForEntity(
                "/api/agents/chat/product/domain/" + runtimeId + "/api/undeclared/11",
                String.class);
        assertEquals(HttpStatus.NOT_FOUND, undeclared.getStatusCode());
    }
}
