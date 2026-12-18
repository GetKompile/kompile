/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipelines.framework.api.context;

/**
 * Request-scoped listener used by steps to emit real-time output chunks (such as audio PCM frames)
 * incrementally while the step is still executing.
 */
@FunctionalInterface
public interface PipelineStreamListener {
    String CONTEXT_KEY = PipelineStreamListener.class.getName();

    void onChunk(PipelineStreamChunk chunk);

    static PipelineStreamListener from(Context context) {
        return context == null ? null
                : context.get(CONTEXT_KEY, PipelineStreamListener.class).orElse(null);
    }

    static void emit(Context context, PipelineStreamChunk chunk) {
        PipelineStreamListener listener = from(context);
        if (listener != null && chunk != null) {
            listener.onChunk(chunk);
        }
    }
}
