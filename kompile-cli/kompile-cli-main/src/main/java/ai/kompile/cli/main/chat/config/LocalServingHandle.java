/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.config;

import java.net.URI;

/**
 * Runtime-agnostic handle for an optional local model-serving subprocess pool.
 * Keeps {@link ChatConfig} and {@link DirectLlmClient} decoupled from the concrete
 * {@code LocalServingRuntimePool} and model-manager implementation.
 */
public interface LocalServingHandle {

    /** Acquire a request-scoped lease on a running local serving child. */
    Lease acquire() throws Exception;

    /** Return a handle bound to the target chat config's model, preserving explicit artifacts. */
    LocalServingHandle forChatConfig(ChatConfig config);

    /** A request-scoped reference to a local serving child. */
    interface Lease extends AutoCloseable {
        URI baseUrl();

        Object coordinationLock();

        @Override
        void close();
    }
}
