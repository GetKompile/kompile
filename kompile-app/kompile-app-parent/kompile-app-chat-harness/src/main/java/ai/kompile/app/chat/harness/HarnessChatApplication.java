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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.ProductChatPolicy;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.gc.SessionTmpGcTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Slim, backend-agnostic Kompile chat webapp (:8081).
 *
 * <p>Serves the Angular chat SPA ({@code kompile-app-ui:chat}) backed directly by the
 * {@code kompile} CLI harness without initializing ND4J, DL4J, Hibernate/JPA, Anserini/Lucene,
 * or local graph/ingest engines. Full RAG, graph exploration, and local model features become
 * available automatically when the user installs full {@code kompile-app-chat} or connects to
 * a remote Kompile server.</p>
 */
@SpringBootApplication(scanBasePackages = "ai.kompile")
public class HarnessChatApplication {

    private static final Logger logger = LoggerFactory.getLogger(HarnessChatApplication.class);

    protected HarnessChatApplication() {
    }

    public static void main(String[] args) {
        enableDefaultWorkspaceMode();
        SpringApplication.run(HarnessChatApplication.class, args);
        Thread sweep = new Thread(SessionTmpGcTarget::sweepAtStartup, "kompile-harness-gc-sweep");
        sweep.setDaemon(true);
        sweep.start();
        logger.info("Kompile Chat Harness is running.");
    }

    /**
     * Enables folder-based project workspace mode by default when launched standalone
     * (outside a vertical product profile and unless {@code --single-chat} / explicit
     * {@code kompile.chat.handoff.mode=single} was requested).
     */
    static void enableDefaultWorkspaceMode() {
        boolean productConfigured = notBlank(System.getProperty(ProductChatPolicy.PROPERTY))
                || notBlank(System.getenv(ProductChatPolicy.ENVIRONMENT));
        if (productConfigured) return;
        boolean explicitMode = notBlank(System.getProperty(WebChatContext.MODE))
                || notBlank(System.getenv(WebChatContext.ENV_MODE));
        if (!explicitMode) {
            System.setProperty(WebChatContext.MODE, "workspace");
        }
        boolean explicitDir = notBlank(System.getProperty(WebChatContext.WORKING_DIRECTORY))
                || notBlank(System.getenv(WebChatContext.ENV_WORKING_DIRECTORY));
        if (!explicitDir && WebChatContext.workspace()) {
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

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
