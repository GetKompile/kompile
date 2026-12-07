/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.app.contextualintelligence;

import ai.kompile.app.runtime.KompileServerRuntime;
import ai.kompile.app.runtime.SubprocessDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * The Kompile <b>Contextual Intelligence</b> process (:8083) — dedicated standalone app for
 * knowledge graphs, schemas, ontologies, OWL RL entailment traces, probabilistic/logical reasoning,
 * grounding, verification, and graph simulation.
 *
 * <p>Packaged as a backend-agnostic Spring Boot {@code PropertiesLauncher} executable JAR so it
 * installs as a lightweight overlay (like {@code local-runtime}) and resolves its ND4J compute
 * backend at launch from the installed {@code local-runtime} companion
 * ({@code lib/kompile-local-runtime.jar}) or {@code lib/backends/*}.</p>
 */
@SpringBootApplication(scanBasePackages = "ai.kompile")
@EnableScheduling
public class ContextualIntelligenceApplication {

    /** No-arg constructor for CGLIB proxy instantiation. */
    protected ContextualIntelligenceApplication() {}

    private static final Logger logger = LoggerFactory.getLogger(ContextualIntelligenceApplication.class);

    public static void main(String[] args) throws Exception {
        KompileServerRuntime.ensureLuceneRuntime();

        if (SubprocessDispatcher.dispatchIfRequested(args)) {
            return;
        }

        try {
            KompileServerRuntime.bootstrap(args);
        } catch (Throwable t) {
            if (isMissingNd4jBackend(t)) {
                System.err.println("=== Contextual Intelligence requires a local ND4J backend ===");
                System.err.println("Install the local-runtime companion first:");
                System.err.println("  kompile install local-runtime");
                System.err.println("Or launch via bin/kompile-contextual-intelligence with -Dloader.path=<path-to-kompile-local-runtime.jar>");
                System.err.flush();
            }
            throw t;
        }

        try {
            SpringApplication app = new SpringApplication(ContextualIntelligenceApplication.class);
            app.addListeners((org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationFailedEvent>) ev -> {
                System.err.println("=== CONTEXTUAL INTELLIGENCE APP FAILED (pre-close event; raw stack) ===");
                if (ev.getException() != null) {
                    ev.getException().printStackTrace(System.err);
                }
                System.err.flush();
            });
            app.run(args);
            KompileServerRuntime.markStartupCompleted();
        } catch (Throwable t) {
            System.err.println("=== Contextual Intelligence startup failed (raw stack, logging may be down) ===");
            t.printStackTrace(System.err);
            logger.error("Contextual Intelligence application startup failed", t);
            throw t;
        }

        logger.info("Kompile Contextual Intelligence is running.");
    }

    private static boolean isMissingNd4jBackend(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            String msg = cur.getMessage();
            String cls = cur.getClass().getName();
            if (cls.contains("NoAvailableBackendException")
                    || (msg != null && (msg.contains("Nd4jBackend") || msg.contains("No ND4J backend")))) {
                return true;
            }
        }
        return false;
    }
}
