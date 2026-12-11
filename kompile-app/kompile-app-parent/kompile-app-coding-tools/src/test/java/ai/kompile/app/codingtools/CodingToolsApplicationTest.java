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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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

    private static final String PREVIOUS_HOME = System.getProperty("user.home");
    private static final String PREVIOUS_DATA_DIR = System.getProperty("kompile.data.dir");

    static {
        // The smoke test must never read the developer's real state: ~/.kompile (diff index, legacy
        // reviews), agent chat histories under the home directory, or the drafts of every project the
        // real diff index knows. Against real data the drafts listing alone took 11-65 s. Both
        // properties are set before Spring starts, because the services resolve paths at construction.
        try {
            Path root = Files.createTempDirectory("kompile-coding-tools-smoke");
            System.setProperty("user.home", Files.createDirectories(root.resolve("home")).toString());
            System.setProperty("kompile.data.dir", Files.createDirectories(root.resolve("project")).toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll
    static void restoreProperties() {
        restore("user.home", PREVIOUS_HOME);
        restore("kompile.data.dir", PREVIOUS_DATA_DIR);
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @SuppressWarnings("rawtypes")
    void servesSpaAndCodingToolsEndpoints(@TempDir Path project) {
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
        assertEquals(0, stats.getBody().get("totalEntries"), "the diff index lives under the temporary home");

        ResponseEntity<List> drafts = restTemplate.getForEntity("/api/drafts", List.class);
        assertEquals(HttpStatus.OK, drafts.getStatusCode());
        assertEquals(List.of(), drafts.getBody(), "no real project's drafts are listed");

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

        ResponseEntity<Map> review = restTemplate.getForEntity(
                "/api/code-reviews/session/smoke-test?projectDirectory={project}", Map.class, project.toString());
        assertEquals(HttpStatus.OK, review.getStatusCode());
        assertEquals("OPEN", review.getBody().get("status"));
        assertEquals(project.toString(), review.getBody().get("projectDirectory"));

        ResponseEntity<Map> noProject = restTemplate.getForEntity("/api/code-reviews/session/smoke-test", Map.class);
        assertEquals(HttpStatus.BAD_REQUEST, noProject.getStatusCode(),
                "reviews live under <project>/.kompile; a request without a project is refused");
        assertTrue(String.valueOf(noProject.getBody().get("error")).contains("projectDirectory is required"));

        ResponseEntity<Map> githubPulls = restTemplate.getForEntity(
                "/api/code-reviews/github?projectDirectory={project}", Map.class, project.toString());
        assertEquals(HttpStatus.OK, githubPulls.getStatusCode(), "the GitHub PR routes are mounted and wired");
        assertEquals(List.of(), githubPulls.getBody().get("reviews"));
    }
}
