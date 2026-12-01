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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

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
        SpringApplication.run(HarnessChatApplication.class, args);
        logger.info("Kompile Chat Harness is running.");
    }
}
