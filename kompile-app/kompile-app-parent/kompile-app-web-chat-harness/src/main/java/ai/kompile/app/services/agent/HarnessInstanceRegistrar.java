/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.app.services.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * Registers running {@code kompile-app-chat-harness} and {@code kompile-app-chat}
 * web instances in {@code <kompile-home>/instances/} with their bound port, PID,
 * canonical Kompile home path, and persistent {@code homeId}.
 *
 * <p>Because each instance registers under {@code <type>-<port>-<pid>}, running
 * two web harness processes against the same Kompile folder is immediately
 * detectable by CLI commands, peer status checks, and the Web UI.</p>
 */
@Component
public class HarnessInstanceRegistrar {

    private static final Logger log = LoggerFactory.getLogger(HarnessInstanceRegistrar.class);

    @Value("${kompile.chat.mode:chat}")
    private String chatMode;

    private volatile Path registeredHome;
    private volatile String registeredName;
    private volatile Thread shutdownHook;

    @EventListener(ServletWebServerInitializedEvent.class)
    public void onWebServerInitialized(ServletWebServerInitializedEvent event) {
        if (event == null || event.getWebServer() == null) return;
        int port = event.getWebServer().getPort();
        if (port <= 0) return;
        String type = "harness".equalsIgnoreCase(chatMode) ? "chat-harness" : "chat";
        registerForPort(port, type, KompileHome.homeDirectory().toPath());
    }

    /** Registers this JVM in {@code kompileHome/instances/} and warns if duplicate web instances share the home. */
    List<InstanceInfo> registerForPort(int port, String type, Path kompileHome) {
        try {
            Path canonicalHome = KompileHomeIdentity.canonicalize(kompileHome);
            KompileHomeIdentity id = KompileHomeIdentity.loadOrCreate(canonicalHome);
            long pid = ProcessHandle.current().pid();
            String safeType = (type == null || type.isBlank()) ? "chat-harness" : type.trim();
            String instanceName = safeType + "-" + port + "-" + pid;

            InstanceInfo info = InstanceInfo.builder()
                    .name(instanceName)
                    .type(safeType)
                    .port(port)
                    .pid(pid)
                    .kompileHome(id.canonicalPath())
                    .homeId(id.homeId())
                    .startedAt(Instant.now())
                    .build();

            InstanceRegistry.register(canonicalHome, info);
            this.registeredHome = canonicalHome;
            this.registeredName = instanceName;

            Thread hook = new Thread(this::unregisterQuietly, "kompile-harness-instance-unregister");
            try {
                Runtime.getRuntime().addShutdownHook(hook);
                this.shutdownHook = hook;
            } catch (IllegalStateException ignored) {
                // JVM already shutting down.
            }

            List<InstanceInfo> liveWeb = InstanceRegistry.listLiveWebInstances(canonicalHome);
            if (liveWeb.size() > 1) {
                log.warn("Detected {} live web/chat instances sharing the same Kompile home ({}, homeId={}): {}. "
                                + "They share local files directly and are not separate sync peers.",
                        liveWeb.size(), id.canonicalPath(), id.homeId(), liveWeb);
            } else {
                log.info("Registered web instance {} (port={}, pid={}, homeId={})",
                        instanceName, port, pid, id.homeId());
            }
            return liveWeb;
        } catch (IOException e) {
            log.warn("Could not register web harness instance: {}", e.getMessage());
            return List.of();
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
        if (home == null || name == null) return;
        this.registeredName = null;
        try {
            InstanceRegistry.unregister(home, name);
        } catch (Exception ignored) {
            // Best-effort cleanup.
        }
    }
}
