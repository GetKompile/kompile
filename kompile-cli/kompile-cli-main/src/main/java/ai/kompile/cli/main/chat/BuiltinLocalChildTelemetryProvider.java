/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.tools.grounding.LocalEmbeddingRuntime;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Default {@link LocalChildTelemetryProvider} backed by the in-process local
 * embedding and serving pools when local runtimes are enabled.
 */
public final class BuiltinLocalChildTelemetryProvider implements LocalChildTelemetryProvider {

    @Override
    public Map<String, Object> embeddingStatus(Path projectRoot) {
        if (!InstalledCliExtensions.isLocalRuntimePresent()) {
            return Map.of("running", false, "state", "local-runtime inactive (remote-only mode)");
        }
        return LocalEmbeddingRuntime.runtimeStatus(projectRoot);
    }

    @Override
    public List<ServingEndpoint> residentServingEndpoints() {
        if (!InstalledCliExtensions.isLocalRuntimePresent()) {
            return List.of();
        }
        List<ServingEndpoint> endpoints = new ArrayList<>();
        for (KompileLocalServingBootstrap.StartupResult runtime : LocalServingRuntimePool.residentRuntimes()) {
            Process child = runtime.process();
            if (child != null && child.isAlive() && runtime.baseUrl() != null) {
                endpoints.add(new ServingEndpoint(child.pid(), runtime.baseUrl()));
            }
        }
        return endpoints;
    }
}
