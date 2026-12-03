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
package ai.kompile.cli.common.agent.acp;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Pool of warm generic ACP agent processes ({@link AcpClientSession}) for one-shot turns,
 * keyed by {@link AcpClientSession.Launch#identity()}.
 */
public final class AcpClientPool implements AutoCloseable {

    private record Idle(String identity, AcpClientSession session) {}

    private final int maxIdle;
    private final Deque<Idle> idle = new ArrayDeque<>();
    private boolean closed;

    public AcpClientPool(int maxIdle) {
        this.maxIdle = Math.max(0, maxIdle);
    }

    public AcpClientSession.TurnResult run(
            AcpClientSession.Launch launch,
            String model,
            String prompt,
            List<AcpContent> attachments,
            Consumer<AcpEvent> onEvent,
            Consumer<AcpSessionUpdate> onUpdate,
            BooleanSupplier cancelled,
            long timeoutMs,
            Consumer<AcpClientSession> onStarted)
            throws AcpClientSession.NotStartedException, AcpClientSession.TurnFailedException {
        Objects.requireNonNull(launch, "launch");
        AcpClientSession session = take(launch.identity());
        boolean reusable = false;
        try {
            session.forgetSession();
            session.open(launch, null);
            if (model != null && !model.isBlank()) {
                try {
                    session.setConfigOption("model", model);
                } catch (Exception ignored) {
                    // Agent may not expose a 'model' config option; proceed with its default.
                }
            }
            if (onStarted != null) onStarted.accept(session);
            AcpClientSession.TurnResult result = session.prompt(
                    prompt, attachments, onEvent, onUpdate, cancelled, timeoutMs);
            reusable = true;
            return result;
        } finally {
            if (reusable) give(launch.identity(), session);
            else session.close();
        }
    }

    public synchronized int idleCount() {
        return idle.size();
    }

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

    private AcpClientSession take(String identity) {
        synchronized (this) {
            Iterator<Idle> it = idle.iterator();
            while (it.hasNext()) {
                Idle entry = it.next();
                if (Objects.equals(entry.identity(), identity)) {
                    it.remove();
                    if (entry.session().isRunning()) return entry.session();
                    entry.session().close();
                }
            }
        }
        return new AcpClientSession();
    }

    private void give(String identity, AcpClientSession session) {
        AcpClientSession evicted = null;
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
