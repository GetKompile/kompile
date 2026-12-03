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

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Optional SPI supplying read-only telemetry for local embedding and model-serving
 * child processes. Decouples {@link ChatResourceSampler} from ND4J/model-manager
 * runtimes so stripped remote-only harnesses compile without local ML dependencies.
 */
public interface LocalChildTelemetryProvider {

    record ServingEndpoint(long pid, URI baseUrl) { }

    /** Passive status snapshot of any running folder-local embedding worker. */
    Map<String, Object> embeddingStatus(Path projectRoot);

    /** Passive inventory of resident local model-serving children (never launches one). */
    List<ServingEndpoint> residentServingEndpoints();
}
