/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.pipelines.framework.api.context;

/**
 * Request-scoped cooperative cancellation signal checked by long-running or streaming pipeline
 * steps (for example between TTS chunks during conversational barge-in) so execution can stop
 * cleanly without tearing down a warm runtime subprocess.
 */
@FunctionalInterface
public interface PipelineCancellationToken {
    String CONTEXT_KEY = PipelineCancellationToken.class.getName();

    boolean isCancelled();

    static PipelineCancellationToken from(Context context) {
        return context == null ? null
                : context.get(CONTEXT_KEY, PipelineCancellationToken.class).orElse(null);
    }

    static boolean isCancelled(Context context) {
        PipelineCancellationToken token = from(context);
        return (token != null && token.isCancelled()) || Thread.currentThread().isInterrupted();
    }
}
