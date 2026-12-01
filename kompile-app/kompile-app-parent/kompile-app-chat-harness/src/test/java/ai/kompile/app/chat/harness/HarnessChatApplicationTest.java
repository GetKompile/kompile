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
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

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

        ResponseEntity<String> spa = restTemplate.getForEntity("/", String.class);
        assertEquals(HttpStatus.OK, spa.getStatusCode());
        assertNotNull(spa.getBody());
        assertTrue(spa.getBody().toLowerCase().contains("<html"));
    }
}
