/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.metrics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.concurrent.Callable;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Request-scoped sink for provider-reported model usage (Task 7).
 *
 * <p>A scope is opened for the duration of ONE tool invocation's execution. Any
 * provider usage arriving at a verified model-completion boundary while the scope is
 * open on the SAME thread is attributed to that invocation as a
 * {@link ModelUsageEvent} with {@code PROVIDER_REPORTED} reporting. No scope open →
 * capture is a no-op (uninstrumented paths stay unavailable, never zero). No global
 * session-counter subtraction, no proportional allocation, no synthesis from text.</p>
 *
 * <p>Scopes NEST (subagent/model-backed guard inner calls attribute to the innermost
 * open invocation — a true child execution with its own invocation id). Background
 * executions open their own scope on their worker thread under the SAME invocation id
 * (the ack already linked that id), so events never attach to the wrong invocation.</p>
 */
public final class ModelUsageScope {

    private static final ThreadLocal<Deque<OpenScope>> STACK = ThreadLocal.withInitial(ArrayDeque::new);
    private static final AtomicLong EVENT_SEQ = new AtomicLong(0);

    /** Events are appended from every thread the invocation's work runs on (see {@link #bind}). */
    private record OpenScope(String invocationId, List<ModelUsageEvent> events) {}

    /**
     * Opaque reference to an open scope. Work an invocation hands to another thread (a
     * subagent batch's worker pool, a child process's output reader) carries it so the
     * usage that thread observes is attributed to the invocation that caused it.
     */
    public static final class Handle {
        private final OpenScope scope;

        private Handle(OpenScope scope) {
            this.scope = scope;
        }

        public String invocationId() {
            return scope.invocationId();
        }
    }

    private ModelUsageScope() {
    }

    /** Open a usage scope for an invocation on the current thread. */
    public static void open(String invocationId) {
        if (invocationId == null || invocationId.isBlank()) {
            return;
        }
        STACK.get().push(new OpenScope(invocationId, Collections.synchronizedList(new ArrayList<>())));
    }

    /** The innermost scope open on this thread, or {@code null} when none is. */
    public static Handle current() {
        OpenScope top = STACK.get().peek();
        return top == null ? null : new Handle(top);
    }

    /**
     * Run {@code task} with {@code handle}'s scope as the innermost scope on whatever thread
     * runs it, so {@link #capture} there attributes to that invocation. A null handle
     * returns the task unchanged (uninstrumented stays unavailable).
     */
    public static Runnable bind(Handle handle, Runnable task) {
        if (handle == null || task == null) return task;
        return () -> {
            Deque<OpenScope> stack = STACK.get();
            stack.push(handle.scope);
            try {
                task.run();
            } finally {
                unbind(stack, handle.scope);
            }
        };
    }

    /** {@link #bind(Handle, Runnable)} for value-returning work. */
    public static <T> Callable<T> bind(Handle handle, Callable<T> task) {
        if (handle == null || task == null) return task;
        return () -> {
            Deque<OpenScope> stack = STACK.get();
            stack.push(handle.scope);
            try {
                return task.call();
            } finally {
                unbind(stack, handle.scope);
            }
        };
    }

    private static void unbind(Deque<OpenScope> stack, OpenScope scope) {
        stack.removeFirstOccurrence(scope);
        if (stack.isEmpty()) STACK.remove(); // pooled threads keep no stale scope
    }

    /**
     * Attribute provider usage to an explicit scope from any thread. For callbacks whose
     * thread is not under the caller's control (provider stream readers). No-op on null.
     */
    public static void capture(Handle handle, String provider, String modelId,
                               long inputTokens, long outputTokens,
                               long cacheReadTokens, long cacheWriteTokens) {
        capture(handle, provider, modelId, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, null);
    }

    /** Attribute provider usage (and optional resolved USD price; null when unpriced) to an explicit scope. */
    public static void capture(Handle handle, String provider, String modelId,
                               long inputTokens, long outputTokens,
                               long cacheReadTokens, long cacheWriteTokens, Double costUsd) {
        if (handle == null) return;
        try {
            append(handle.scope, provider, modelId, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, costUsd);
        } catch (Exception ignored) {
            // never disturb the model call path
        }
    }

    /**
     * Hook for verified model-completion boundaries: attributes provider usage to the
     * innermost open scope on this thread, or silently no-ops when none is open.
     * Never throws; accounting must not disturb the caller.
     */
    public static void capture(String provider, String modelId,
                               long inputTokens, long outputTokens,
                               long cacheReadTokens, long cacheWriteTokens) {
        capture(provider, modelId, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, null);
    }

    /** Same as {@link #capture(String, String, long, long, long, long)} with an optional resolved USD price. */
    public static void capture(String provider, String modelId,
                               long inputTokens, long outputTokens,
                               long cacheReadTokens, long cacheWriteTokens, Double costUsd) {
        try {
            Deque<OpenScope> stack = STACK.get();
            if (stack.isEmpty()) {
                return; // uninstrumented path: unavailable, not zero
            }
            append(stack.peek(), provider, modelId, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, costUsd);
        } catch (Exception ignored) {
            // never disturb the model call path
        }
    }

    private static void append(OpenScope top, String provider, String modelId,
                               long inputTokens, long outputTokens,
                               long cacheReadTokens, long cacheWriteTokens, Double costUsd) {
        long seq = EVENT_SEQ.incrementAndGet();
        Double validCost = costUsd != null && Double.isFinite(costUsd) && costUsd >= 0.0 ? costUsd : null;
        top.events().add(new ModelUsageEvent(
                top.invocationId() + "-evt-" + seq,
                top.invocationId(),
                provider,
                modelId,
                "generation",
                inputTokens > 0 ? inputTokens : null,
                outputTokens > 0 ? outputTokens : null,
                null,                       // reasoning split unavailable at this boundary
                cacheReadTokens > 0 ? cacheReadTokens : null,
                cacheWriteTokens > 0 ? cacheWriteTokens : null,
                null,                       // inclusion semantics unknown here — honest nulls
                null,
                false,                      // boundary delivers per-request totals (not cumulative)
                inputTokens + outputTokens > 0 ? inputTokens + outputTokens : null,
                null, System.currentTimeMillis(),
                null,                       // provider request id unavailable at this boundary
                ModelUsageEvent.UsageReporting.PROVIDER_REPORTED,
                validCost));
    }

    /**
     * Close the innermost scope and return its events (for attachment to a
     * {@link ToolCallUsage}). Returns an empty list when no scope is open. Idempotent:
     * a closed scope is gone, later closes pop nothing extra beyond balance.
     */
    public static List<ModelUsageEvent> closeAndCollect() {
        Deque<OpenScope> stack = STACK.get();
        OpenScope scope = stack.poll();
        return scope == null ? List.of() : snapshot(scope);
    }

    private static List<ModelUsageEvent> snapshot(OpenScope scope) {
        synchronized (scope.events()) {
            return List.copyOf(scope.events());
        }
    }

    /**
     * Close ALL scopes on this thread (exception/cancellation safety): drops any open
     * scope so a pooled thread can never attribute a later invocation's usage to a
     * stale scope. Returns events of the innermost scope if it was still open.
     */
    public static List<ModelUsageEvent> clearThread() {
        Deque<OpenScope> stack = STACK.get();
        List<ModelUsageEvent> innermost = List.of();
        OpenScope scope = stack.poll();
        if (scope != null) {
            innermost = snapshot(scope);
        }
        stack.clear();
        STACK.remove();
        return innermost;
    }

    /** Depth of open scopes on this thread (test/diagnostic). */
    public static int depth() {
        return STACK.get().size();
    }

    /** Test support: serialize an event list into a ToolCallUsage-compatible list. */
    public static List<ModelUsageEvent> copy(List<ModelUsageEvent> events) {
        return events == null ? List.of() : List.copyOf(events);
    }
}
