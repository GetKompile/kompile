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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Slim, backend-agnostic Kompile Coding Tools companion app (:8084).
 *
 * <p>Serves the Angular Coding Tools SPA ({@code kompile-app-ui:coding-tools}) providing a
 * GitHub-like pull-request/diff browser &amp; reviewer over the Diff Index, version-controlled
 * JGit Drafts, conversation sessions, Git commit history, and local Code Index — without
 * initializing ND4J, DL4J, Hibernate/JPA, or Anserini/Lucene.</p>
 */
@SpringBootApplication(scanBasePackages = "ai.kompile")
public class CodingToolsApplication {

    private static final Logger logger = LoggerFactory.getLogger(CodingToolsApplication.class);

    protected CodingToolsApplication() {}

    public static void main(String[] args) {
        initializeWorkspaceDirectory();
        SpringApplication.run(CodingToolsApplication.class, args);
        logger.info("Kompile Coding Tools is running.");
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
