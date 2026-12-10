/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.codingtools;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = CodingToolsApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "kompile.contextual-intelligence.probe=false",
                "kompile.crawl-manager.probe=false",
                "kompile.coding-tools.probe=false"
        }
)
class CodingToolsApplicationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @SuppressWarnings("rawtypes")
    void servesSpaAndCodingToolsEndpoints() {
        ResponseEntity<String> index = restTemplate.getForEntity("/", String.class);
        assertEquals(HttpStatus.OK, index.getStatusCode());
        assertNotNull(index.getBody());
        assertTrue(index.getBody().contains("Kompile Coding Tools"));

        ResponseEntity<Map> status = restTemplate.getForEntity("/api/setup/status", Map.class);
        assertEquals(HttpStatus.OK, status.getStatusCode());
        assertEquals(Boolean.TRUE, status.getBody().get("setupComplete"));
        assertEquals(Boolean.TRUE, status.getBody().get("codingTools"));

        ResponseEntity<Map> config = restTemplate.getForEntity("/api/config", Map.class);
        assertEquals(HttpStatus.OK, config.getStatusCode());
        assertEquals("coding-tools", config.getBody().get("mode"));

        ResponseEntity<Map> stats = restTemplate.getForEntity("/api/diff-index/stats", Map.class);
        assertEquals(HttpStatus.OK, stats.getStatusCode());
        assertNotNull(stats.getBody());

        ResponseEntity<String> drafts = restTemplate.getForEntity("/api/drafts", String.class);
        assertEquals(HttpStatus.OK, drafts.getStatusCode());

        ResponseEntity<String> conversations = restTemplate.getForEntity("/api/coding/conversations", String.class);
        assertEquals(HttpStatus.OK, conversations.getStatusCode());

        ResponseEntity<Map> builds = restTemplate.getForEntity("/api/coding/builds", Map.class);
        assertEquals(HttpStatus.OK, builds.getStatusCode());
        assertNotNull(builds.getBody());
        assertTrue(builds.getBody().containsKey("builds"));

        ResponseEntity<Map> milestones = restTemplate.getForEntity("/api/coding/milestones", Map.class);
        assertEquals(HttpStatus.OK, milestones.getStatusCode());
        assertNotNull(milestones.getBody());
        assertTrue(milestones.getBody().containsKey("milestones"));

        ResponseEntity<Map> scriptRuns = restTemplate.getForEntity("/api/coding/scripts/runs", Map.class);
        assertEquals(HttpStatus.OK, scriptRuns.getStatusCode());
        assertNotNull(scriptRuns.getBody());
        assertTrue(scriptRuns.getBody().containsKey("runs"));

        ResponseEntity<String> scriptRegistry = restTemplate.getForEntity("/api/coding/scripts/registry", String.class);
        assertEquals(HttpStatus.OK, scriptRegistry.getStatusCode());

        ResponseEntity<Map> review = restTemplate.getForEntity("/api/code-reviews/session/smoke-test", Map.class);
        assertEquals(HttpStatus.OK, review.getStatusCode());
        assertEquals("OPEN", review.getBody().get("status"));
    }
}
