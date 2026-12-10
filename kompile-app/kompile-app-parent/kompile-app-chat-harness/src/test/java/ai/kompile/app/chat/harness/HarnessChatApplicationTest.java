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

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = HarnessChatApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HarnessChatApplicationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void classpathHasZeroMlGraphOrHibernateRuntimeDependencies() {
        ClassLoader cl = HarnessChatApplication.class.getClassLoader();
        assertNull(cl.getResource("org/nd4j/linalg/factory/Nd4j.class"),
                "Slim chat harness must not pull ND4J");
        assertNull(cl.getResource("org/hibernate/SessionFactory.class"),
                "Slim chat harness must not pull Hibernate");
        assertNull(cl.getResource("io/anserini/encoder/samediff/GenericDenseSameDiffEncoder.class"),
                "Slim chat harness must not pull Anserini/SameDiff");
        assertNull(cl.getResource("ai/kompile/graph/reasoning/unified/UnifiedGraph.class"),
                "Slim chat harness must not pull graph reasoning");
        assertNotNull(cl.getResource("static/index.html"),
                "Slim chat harness must bundle the Angular chat SPA (kompile-app-ui:chat)");
    }

    @Test
    void bootsAndServesSetupConfigHealthWorkspacesSkillsAndSpa() {
        ResponseEntity<Map> setup = restTemplate.getForEntity("/api/setup/status", Map.class);
        assertEquals(HttpStatus.OK, setup.getStatusCode());
        assertEquals(Boolean.TRUE, setup.getBody().get("setupComplete"));
        assertEquals("harness", setup.getBody().get("mode"));

        ResponseEntity<Map> config = restTemplate.getForEntity("/api/config", Map.class);
        assertEquals(HttpStatus.OK, config.getStatusCode());
        assertEquals("harness", config.getBody().get("mode"));

        ResponseEntity<Map> health = restTemplate.getForEntity("/api/agents/chat/health", Map.class);
        assertEquals(HttpStatus.OK, health.getStatusCode());
        assertEquals("ok", health.getBody().get("status"));
        assertEquals("harness", health.getBody().get("mode"));

        ResponseEntity<String> skills = restTemplate.getForEntity("/api/skills", String.class);
        assertEquals(HttpStatus.OK, skills.getStatusCode());

        ResponseEntity<Map> blobStores = restTemplate.getForEntity("/api/agents/chat/sources/blob-stores", Map.class);
        assertEquals(HttpStatus.OK, blobStores.getStatusCode());
        assertEquals(Boolean.TRUE, blobStores.getBody().get("ok"));

        ResponseEntity<Map> sourcesStatus = restTemplate.getForEntity("/api/agents/chat/sources", Map.class);
        assertEquals(HttpStatus.OK, sourcesStatus.getStatusCode());
        assertEquals(Boolean.TRUE, sourcesStatus.getBody().get("ok"));

        ResponseEntity<Map> storageConfig = restTemplate.getForEntity("/api/agents/chat/storage/config", Map.class);
        assertEquals(HttpStatus.OK, storageConfig.getStatusCode());
        assertEquals(Boolean.TRUE, storageConfig.getBody().get("ok"));
        assertNotNull(storageConfig.getBody().get("config"));
        assertNotNull(storageConfig.getBody().get("logRetention"));

        ResponseEntity<String> spa = restTemplate.getForEntity("/", String.class);
        assertEquals(HttpStatus.OK, spa.getStatusCode());
        assertNotNull(spa.getBody());
        assertTrue(spa.getBody().toLowerCase().contains("<html"));
    }

    @Test
    void servesContextBudgetCompactSkipPermissionsAndStorageRedirect() {
        ResponseEntity<Map> budget = restTemplate.getForEntity("/api/agents/chat/context-budget?agentName=coder", Map.class);
        assertEquals(HttpStatus.OK, budget.getStatusCode());
        assertEquals("coder", budget.getBody().get("agentName"));
        assertEquals("kompile-cli-main", budget.getBody().get("source"));

        ResponseEntity<Map> defaultBudget = restTemplate.getForEntity("/api/agents/chat/context-budget", Map.class);
        assertEquals(HttpStatus.OK, defaultBudget.getStatusCode());
        assertEquals("coder", defaultBudget.getBody().get("agentName"));

        ResponseEntity<Map> endpoints = restTemplate.getForEntity("/api/service-endpoints", Map.class);
        assertEquals(HttpStatus.OK, endpoints.getStatusCode());
        assertEquals("harness", endpoints.getBody().get("mode"));

        ResponseEntity<Map> chatDep = restTemplate.getForEntity("/api/service-endpoints/dependencies/chat", Map.class);
        assertEquals(HttpStatus.OK, chatDep.getStatusCode());
        assertEquals(Boolean.TRUE, chatDep.getBody().get("reachable"));

        ResponseEntity<Map> compact = restTemplate.postForEntity("/api/agents/chat/compact", Map.of("agentName", "coder"), Map.class);
        assertEquals(HttpStatus.OK, compact.getStatusCode());
        assertEquals(Boolean.FALSE, compact.getBody().get("compacted"));
        assertEquals("kompile-cli-main", compact.getBody().get("managedBy"));

        ResponseEntity<Map> skip = restTemplate.exchange(
                "/api/agents/chat/agents/coder/skip-permissions",
                org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(Map.of("skipPermissions", false)),
                Map.class);
        assertEquals(HttpStatus.OK, skip.getStatusCode());
        assertEquals("coder", skip.getBody().get("agent"));
        assertEquals(Boolean.FALSE, skip.getBody().get("skipPermissions"));
        assertEquals("request", skip.getBody().get("scope"));

        ResponseEntity<String> storage = restTemplate.getForEntity("/storage", String.class);
        assertEquals(HttpStatus.OK, storage.getStatusCode());

        ResponseEntity<String> settings = restTemplate.getForEntity("/settings", String.class);
        assertEquals(HttpStatus.OK, settings.getStatusCode());

        ResponseEntity<String> channels = restTemplate.getForEntity("/channels?guild_id=1580440760795406428", String.class);
        assertEquals(HttpStatus.OK, channels.getStatusCode());
        assertNotNull(channels.getBody());
        assertTrue(channels.getBody().toLowerCase().contains("<html"));

        ResponseEntity<String> singleChat = restTemplate.getForEntity("/single-chat", String.class);
        assertEquals(HttpStatus.OK, singleChat.getStatusCode());

        HttpHeaders htmlHeaders = new HttpHeaders();
        htmlHeaders.setAccept(List.of(MediaType.TEXT_HTML));
        ResponseEntity<String> missingHtml = restTemplate.exchange(
                "/missing-browser-route?code=abc&guild_id=123",
                HttpMethod.GET,
                new HttpEntity<>(htmlHeaders),
                String.class);
        assertEquals(HttpStatus.NOT_FOUND, missingHtml.getStatusCode());
        assertNotNull(missingHtml.getBody());
        assertTrue(missingHtml.getBody().contains("Kompile Chat Harness"));
        assertTrue(missingHtml.getBody().contains("/#/channels"));
        assertFalse(missingHtml.getBody().contains("Whitelabel Error Page"));

        ResponseEntity<Map> missingApi = restTemplate.getForEntity("/api/does-not-exist-endpoint", Map.class);
        assertEquals(HttpStatus.NOT_FOUND, missingApi.getStatusCode());
        assertNotNull(missingApi.getBody());
        assertEquals(404, missingApi.getBody().get("status"));

        ResponseEntity<Map> product = restTemplate.getForEntity("/api/agents/chat/product", Map.class);
        assertEquals(HttpStatus.OK, product.getStatusCode());
        assertEquals(Boolean.FALSE, product.getBody().get("enabled"));
    }

    @Test
    void standaloneHarnessEnablesWorkspaceModeUnlessSingleOrProductRequested() {
        String prevMode = System.getProperty(ai.kompile.cli.common.WebChatContext.MODE);
        String prevDir = System.getProperty(ai.kompile.cli.common.WebChatContext.WORKING_DIRECTORY);
        String prevProduct = System.getProperty(ai.kompile.cli.common.ProductChatPolicy.PROPERTY);
        try {
            System.clearProperty(ai.kompile.cli.common.WebChatContext.MODE);
            System.clearProperty(ai.kompile.cli.common.WebChatContext.WORKING_DIRECTORY);
            System.clearProperty(ai.kompile.cli.common.ProductChatPolicy.PROPERTY);
            HarnessChatApplication.enableDefaultWorkspaceMode();
            assertEquals("workspace", System.getProperty(ai.kompile.cli.common.WebChatContext.MODE));
            assertNotNull(System.getProperty(ai.kompile.cli.common.WebChatContext.WORKING_DIRECTORY));

            System.setProperty(ai.kompile.cli.common.WebChatContext.MODE, "single");
            HarnessChatApplication.enableDefaultWorkspaceMode();
            assertEquals("single", System.getProperty(ai.kompile.cli.common.WebChatContext.MODE));

            System.clearProperty(ai.kompile.cli.common.WebChatContext.MODE);
            System.setProperty(ai.kompile.cli.common.ProductChatPolicy.PROPERTY, "/tmp/product.json");
            HarnessChatApplication.enableDefaultWorkspaceMode();
            assertNull(System.getProperty(ai.kompile.cli.common.WebChatContext.MODE));
        } finally {
            restoreProp(ai.kompile.cli.common.WebChatContext.MODE, prevMode);
            restoreProp(ai.kompile.cli.common.WebChatContext.WORKING_DIRECTORY, prevDir);
            restoreProp(ai.kompile.cli.common.ProductChatPolicy.PROPERTY, prevProduct);
        }
    }

    private static void restoreProp(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
