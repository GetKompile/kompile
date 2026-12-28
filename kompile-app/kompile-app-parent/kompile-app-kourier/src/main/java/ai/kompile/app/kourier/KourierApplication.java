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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Slim, backend-agnostic Kompile Kourier companion app (:8085).
 *
 * <p>Serves the Angular Kourier SPA ({@code kompile-app-ui:kourier}) providing multi-peer
 * scheduling, calendar reminders, active conversation event indexing (blocked &amp; concluded
 * agent cards), shared inboxes, and one-click Web Harness auto-connect — without initializing
 * ND4J, DL4J, Hibernate/JPA, or Anserini/Lucene.</p>
 */
@SpringBootApplication(scanBasePackages = "ai.kompile")
public class KourierApplication {

    private static final Logger logger = LoggerFactory.getLogger(KourierApplication.class);

    protected KourierApplication() { }

    public static void main(String[] args) {
        initializeWorkspaceDirectory();
        SpringApplication.run(KourierApplication.class, args);
        logger.info("Kompile Kourier is running.");
    }

    static void initializeWorkspaceDirectory() {
        String existing = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        if (existing != null && !existing.isBlank()) {
            return;
        }
        String env = System.getenv(WebChatContext.ENV_WORKING_DIRECTORY);
        if (env != null && !env.isBlank()) {
            System.setProperty(WebChatContext.WORKING_DIRECTORY, env.trim());
            return;
        }
        Path fallback = KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize();
        if (!Files.isDirectory(fallback)) {
            fallback = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        }
        if (Files.isDirectory(fallback)) {
            try {
                System.setProperty(WebChatContext.WORKING_DIRECTORY, fallback.toRealPath().toString());
            } catch (Exception ignored) {
                System.setProperty(WebChatContext.WORKING_DIRECTORY, fallback.toString());
            }
        }
    }
}
