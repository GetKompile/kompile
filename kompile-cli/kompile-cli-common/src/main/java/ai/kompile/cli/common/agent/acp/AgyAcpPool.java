/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Warm {@code agy acp} servers for one-shot turns: each turn gets a fresh conversation on an
 * idle server started for the same {@link AgyAcpSession.Launch#identity()}, or on a new one.
 * A server goes back to the pool after a turn that settled normally; one whose turn failed,
 * was cancelled or timed out is stopped. Turns run concurrently, one per server.
 */
public final class AgyAcpPool implements AutoCloseable {

    private record Idle(String identity, AgyAcpSession session) {}

    private final int maxIdle;
    private final Deque<Idle> idle = new ArrayDeque<>();
    private boolean closed;

    /** @param maxIdle servers kept warm between turns; 0 stops each server after its turn */
    public AgyAcpPool(int maxIdle) {
        this.maxIdle = Math.max(0, maxIdle);
    }

    /**
     * Run {@code prompt} as a new conversation. {@code model} (when not blank) is selected
     * first. {@code onStarted} sees the session once it is open — its process and any MCP
     * servers it left out — before the prompt is sent.
     */
    public AgyAcpSession.TurnResult run(AgyAcpSession.Launch launch, String model, String prompt,
                                        Consumer<AcpEvent> onEvent, BooleanSupplier cancelled, long timeoutMs,
                                        Consumer<AgyAcpSession> onStarted)
            throws AgyAcpSession.NotStartedException, AgyAcpSession.TurnFailedException {
        Objects.requireNonNull(launch, "launch");
        AgyAcpSession session = take(launch.identity());
        boolean reusable = false;
        try {
            session.forgetSession();
            session.open(launch, null);
            session.selectOption("model", model);
            if (onStarted != null) onStarted.accept(session);
            AgyAcpSession.TurnResult result = session.prompt(prompt, onEvent, cancelled, timeoutMs);
            reusable = true;
            return result;
        } finally {
            if (reusable) give(launch.identity(), session);
            else session.close();
        }
    }

    /** Servers kept warm right now. */
    public synchronized int idleCount() {
        return idle.size();
    }

    /** Stop every idle server; turns running now stop their servers when they end. */
    @Override
    public void close() {
        List<Idle> stopping;
        synchronized (this) {
            closed = true;
            stopping = List.copyOf(idle);
            idle.clear();
        }
        stopping.forEach(entry -> entry.session().close());
    }

    private AgyAcpSession take(String identity) {
        synchronized (this) {
            Iterator<Idle> entries = idle.iterator();
            while (entries.hasNext()) {
                Idle entry = entries.next();
                if (Objects.equals(entry.identity(), identity)) {
                    entries.remove();
                    if (entry.session().isRunning()) return entry.session();
                    entry.session().close();
                }
            }
        }
        return new AgyAcpSession();
    }

    private void give(String identity, AgyAcpSession session) {
        AgyAcpSession evicted = null;
        synchronized (this) {
            if (!closed && maxIdle > 0 && session.isRunning()) {
                idle.addFirst(new Idle(identity, session));
                if (idle.size() > maxIdle) evicted = idle.removeLast().session();
                session = null;
            }
        }
        if (session != null) session.close();
        if (evicted != null) evicted.close();
    }
}
