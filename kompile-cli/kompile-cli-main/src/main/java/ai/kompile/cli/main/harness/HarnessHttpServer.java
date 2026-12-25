/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.harness;

import ai.kompile.cli.main.mcp.McpHttpServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lightweight standalone pure-JDK HTTP/SSE server exposing {@link HarnessHttpRouter}
 * ({@code /v1/**}). Used for embedded hosts, CLI tests, and cross-language SDK integration tests.
 */
public final class HarnessHttpServer implements AutoCloseable {

    private final String host;
    private final int requestedPort;
    private final boolean loopbackOnly;
    private final byte[] bearerTokenBytes;
    private final HarnessRuntimeService runtime;
    private final boolean ownsRuntime;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile HttpServer server;
    private volatile ExecutorService executor;
    private volatile int boundPort;

    public HarnessHttpServer(String host, int port, String bearerToken,
                             HarnessRuntimeService runtime, boolean ownsRuntime) {
        this.host = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        this.requestedPort = port;
        this.loopbackOnly = McpHttpServer.isLoopbackHost(this.host);
        this.bearerTokenBytes = (bearerToken != null && !bearerToken.isBlank())
                ? bearerToken.trim().getBytes(StandardCharsets.UTF_8) : null;
        this.runtime = runtime;
        this.ownsRuntime = ownsRuntime;
    }

    public void start() throws IOException {
        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getByName(host), requestedPort), 0);
        AtomicInteger ids = new AtomicInteger();
        ExecutorService exec = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kompile-harness-http-" + ids.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        http.setExecutor(exec);
        HarnessHttpRouter router = new HarnessHttpRouter(runtime, this::authorize, null);
        http.createContext(HarnessHttpRouter.API_PREFIX, router);
        http.start();
        this.server = http;
        this.executor = exec;
        this.boundPort = http.getAddress().getPort();
    }

    public int port() { return boundPort; }

    public String baseUrl() {
        String h = host.contains(":") ? "[" + host + "]" : host;
        return "http://" + h + ":" + boundPort;
    }

    public HarnessRuntimeService runtime() { return runtime; }

    private boolean authorize(HttpExchange exchange) throws IOException {
        if (loopbackOnly && !isLoopbackOrigin(exchange.getRequestHeaders().getFirst("Origin"))) {
            exchange.sendResponseHeaders(403, -1);
            return false;
        }
        if (bearerTokenBytes != null) {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(401, -1);
                return false;
            }
            byte[] presented = auth.substring(7).trim().getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(presented, bearerTokenBytes)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                exchange.sendResponseHeaders(401, -1);
                return false;
            }
        }
        return true;
    }

    private static boolean isLoopbackOrigin(String origin) {
        if (origin == null || origin.isBlank()) return true;
        try {
            URI uri = URI.create(origin.trim());
            String h = uri.getHost();
            return h != null && McpHttpServer.isLoopbackHost(h);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        HttpServer s = server;
        if (s != null) s.stop(0);
        ExecutorService exec = executor;
        if (exec != null) exec.shutdownNow();
        if (ownsRuntime) {
            runtime.close();
        }
    }
}
