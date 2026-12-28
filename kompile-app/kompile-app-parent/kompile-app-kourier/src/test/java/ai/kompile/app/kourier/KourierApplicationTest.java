/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.kourier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = KourierApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "kompile.contextual-intelligence.probe=false",
                "kompile.crawl-manager.probe=false",
                "kompile.coding-tools.probe=false",
                "kompile.kourier.probe=false"
        }
)
class KourierApplicationTest {

    private static final String PREVIOUS_HOME = System.getProperty("user.home");
    private static final String PREVIOUS_DATA_DIR = System.getProperty("kompile.data.dir");

    static {
        try {
            Path root = Files.createTempDirectory("kompile-kourier-smoke");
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
        if (previous == null) System.clearProperty(key);
        else System.setProperty(key, previous);
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    @SuppressWarnings("rawtypes")
    void servesSpaAndKourierEndpoints() {
        ResponseEntity<String> index = restTemplate.getForEntity("/", String.class);
        assertEquals(HttpStatus.OK, index.getStatusCode());
        assertNotNull(index.getBody());

        ResponseEntity<Map> setup = restTemplate.getForEntity("/api/setup/status", Map.class);
        assertEquals(HttpStatus.OK, setup.getStatusCode());
        assertEquals(Boolean.TRUE, setup.getBody().get("setupComplete"));
        assertEquals("kourier", setup.getBody().get("mode"));

        ResponseEntity<Map> config = restTemplate.getForEntity("/api/config", Map.class);
        assertEquals(HttpStatus.OK, config.getStatusCode());
        assertEquals("kourier", config.getBody().get("mode"));

        ResponseEntity<Map> overview = restTemplate.getForEntity("/api/kourier/overview", Map.class);
        assertEquals(HttpStatus.OK, overview.getStatusCode());
        assertNotNull(overview.getBody().get("peers"));
        assertNotNull(overview.getBody().get("blockedAgents"));
        assertNotNull(overview.getBody().get("concludedAgents"));
    }
}
