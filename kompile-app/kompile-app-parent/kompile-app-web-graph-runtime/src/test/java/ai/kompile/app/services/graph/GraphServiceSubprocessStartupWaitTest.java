/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.graph;

import ai.kompile.app.services.subprocess.GraphMatrixSubprocessLauncher;
import ai.kompile.knowledgegraph.domain.GraphNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link GraphServiceSubprocessClients} waits for a booting/restarting local
 * graph-matrix subprocess rather than immediately failing with {@code java.net.ConnectException}.
 */
@Timeout(20)
class GraphServiceSubprocessStartupWaitTest {

    @Test
    void waitsForDelayedBindBeforeInvokingRpc() throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = probe.getLocalPort();
        }
        String url = "http://127.0.0.1:" + port;
        AtomicBoolean waited = new AtomicBoolean(false);
        AtomicInteger invokeHits = new AtomicInteger(0);
        HttpServer[] holder = new HttpServer[1];
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

        try {
            scheduler.schedule(() -> {
                try {
                    HttpServer server = HttpServer.create(
                            new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 16);
                    server.createContext("/health", exchange -> {
                        byte[] ok = "ok".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, ok.length);
                        try (var out = exchange.getResponseBody()) {
                            out.write(ok);
                        }
                    });
                    server.createContext("/invoke", exchange -> {
                        invokeHits.incrementAndGet();
                        byte[] resp = "{\"ok\":true,\"result\":[{\"id\":42,\"title\":\"doc-a\"}]}"
                                .getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, resp.length);
                        try (var out = exchange.getResponseBody()) {
                            out.write(resp);
                        }
                    });
                    server.start();
                    holder[0] = server;
                } catch (Exception ignored) {
                }
            }, 350, TimeUnit.MILLISECONDS);

            GraphMatrixSubprocessLauncher stubLauncher = new GraphMatrixSubprocessLauncher() {
                private volatile boolean readyState = false;

                @Override
                public String baseUrl() {
                    return url;
                }

                @Override
                public boolean isRunning() {
                    return true;
                }

                @Override
                public boolean isReady() {
                    return readyState;
                }

                @Override
                public void markNotReady() {
                    readyState = false;
                }

                @Override
                public boolean awaitReady(Duration timeout) {
                    waited.set(true);
                    long deadline = System.nanoTime() + timeout.toNanos();
                    while (System.nanoTime() < deadline) {
                        if (holder[0] != null) {
                            readyState = true;
                            return true;
                        }
                        try {
                            Thread.sleep(30);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                    return false;
                }
            };

            var client = new GraphServiceSubprocessClients()
                    .knowledgeGraphServiceSubprocessProxy(stubLauncher, new ObjectMapper());

            List<GraphNode> sources = client.getAllSources();

            assertTrue(waited.get(), "RPC client should await graph-matrix readiness while booting");
            assertEquals(1, invokeHits.get(), "RPC should succeed on the first send once ready");
            assertEquals(1, sources.size());
            assertEquals(42L, sources.get(0).getId());
        } finally {
            scheduler.shutdownNow();
            if (holder[0] != null) {
                holder[0].stop(0);
            }
        }
    }
}
