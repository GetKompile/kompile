/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.staging.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Registers the running Model Staging HTTP server in {@link InstanceRegistry} so peer
 * Kompile applications automatically discover it even when started on a custom {@code --port}.
 * Short-lived CLI mode invocations (bound to ephemeral {@code server.port=0}) are skipped.
 */
@Component
public class StagingInstanceRegistration {

    private static final Logger log = LoggerFactory.getLogger(StagingInstanceRegistration.class);

    private volatile String registeredName;

    @EventListener(WebServerInitializedEvent.class)
    public void onWebServerInitialized(WebServerInitializedEvent event) {
        if ("0".equals(System.getProperty("server.port"))) {
            return;
        }
        int port = event.getWebServer().getPort();
        if (port <= 0) {
            return;
        }
        String name = "model-staging-" + port;
        try {
            InstanceInfo info = InstanceInfo.builder()
                    .name(name)
                    .type("staging")
                    .port(port)
                    .pid(ProcessHandle.current().pid())
                    .projectDir(KompileHome.resolvedProjectDirectory().getAbsolutePath())
                    .kompileHome(KompileHome.homeDirectory().getAbsolutePath())
                    .startedAt(Instant.now())
                    .build();
            InstanceRegistry.register(info);
            this.registeredName = name;
            log.info("Registered Model Staging instance '{}' on port {}", name, port);
        } catch (Exception e) {
            log.debug("Could not register Model Staging instance in InstanceRegistry: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void unregister() {
        String name = this.registeredName;
        if (name != null) {
            try {
                InstanceRegistry.unregister(name);
            } catch (Exception ignored) {
                // Best-effort cleanup on JVM shutdown
            }
            this.registeredName = null;
        }
    }
}
