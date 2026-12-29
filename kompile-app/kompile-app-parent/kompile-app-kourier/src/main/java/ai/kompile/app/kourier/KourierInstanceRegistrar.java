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
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;

/**
 * Registers running {@code kompile-app-kourier} instances in {@code <kompile-home>/instances/}
 * so the Web Harness, sibling companions, and {@code kompile web status} detect Kourier
 * immediately regardless of whether it was started via CLI or cross-launched from the Web Harness,
 * and on both HTTP and HTTPS.
 */
@Component
public class KourierInstanceRegistrar {

    private static final Logger log = LoggerFactory.getLogger(KourierInstanceRegistrar.class);

    private volatile Path registeredHome;
    private volatile String registeredName;
    private volatile Thread shutdownHook;

    @EventListener(ServletWebServerInitializedEvent.class)
    public void onWebServerInitialized(ServletWebServerInitializedEvent event) {
        if (event == null || event.getWebServer() == null) {
            return;
        }
        int port = event.getWebServer().getPort();
        if (port <= 0) {
            return;
        }
        registerForPort(port, KompileHome.homeDirectory().toPath());
    }

    void registerForPort(int port, Path kompileHome) {
        try {
            Path canonicalHome = KompileHomeIdentity.canonicalize(kompileHome);
            KompileHomeIdentity id = KompileHomeIdentity.loadOrCreate(canonicalHome);
            long pid = ProcessHandle.current().pid();
            String instanceName = "kourier-" + port + "-" + pid;

            InstanceInfo info = InstanceInfo.builder()
                    .name(instanceName)
                    .type(CompanionModuleDetector.KOURIER_COMPONENT_ID)
                    .port(port)
                    .pid(pid)
                    .kompileHome(id.canonicalPath())
                    .homeId(id.homeId())
                    .startedAt(Instant.now())
                    .build();

            InstanceRegistry.register(canonicalHome, info);
            this.registeredHome = canonicalHome;
            this.registeredName = instanceName;

            Thread hook = new Thread(this::unregisterQuietly, "kompile-kourier-instance-unregister");
            try {
                Runtime.getRuntime().addShutdownHook(hook);
                this.shutdownHook = hook;
            } catch (IllegalStateException ignored) {
                // JVM already shutting down.
            }
            log.info("Registered Kourier instance {} (port={}, pid={}, homeId={})",
                    instanceName, port, pid, id.homeId());
        } catch (IOException e) {
            log.warn("Could not register Kourier instance: {}", e.getMessage());
        }
    }

    @PreDestroy
    public void onShutdown() {
        unregisterQuietly();
        Thread hook = this.shutdownHook;
        this.shutdownHook = null;
        if (hook != null) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // Shutdown already in progress.
            }
        }
    }

    void unregisterQuietly() {
        Path home = this.registeredHome;
        String name = this.registeredName;
        if (home == null || name == null) {
            return;
        }
        this.registeredName = null;
        try {
            InstanceRegistry.unregister(home, name);
        } catch (Exception ignored) {
            // Best-effort cleanup.
        }
    }
}
