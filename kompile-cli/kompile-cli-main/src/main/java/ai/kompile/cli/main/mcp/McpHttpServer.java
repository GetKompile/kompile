/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.mcp;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.harness.HarnessHttpRouter;
import ai.kompile.cli.main.harness.HarnessRuntimeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Standard MCP HTTP server for the Kompile CLI ({@code kompile serve --port <port>}).
 *
 * <p>Implements both official Model Context Protocol HTTP transports over a pure-JDK
 * {@link HttpServer} with zero extra server dependencies:</p>
 * <ul>
 *   <li><b>Streamable HTTP ({@code 2025-03-26} / {@code 2025-06-18})</b> on {@code /mcp}
 *       (and {@code /mcp/sse}): {@code POST} handles JSON-RPC initialize/requests/notifications
 *       with {@code Mcp-Session-Id}; {@code GET} opens the session's server-to-client SSE
 *       notification stream; {@code DELETE} terminates the session.</li>
 *   <li><b>Legacy HTTP+SSE ({@code 2024-11-05})</b> on {@code /sse} + {@code /message}
 *       (and {@code /mcp/sse} without {@code Mcp-Session-Id} + {@code /mcp/message}):
 *       {@code GET} opens the SSE stream and emits {@code event: endpoint}; {@code POST}
 *       delivers JSON-RPC requests and returns {@code 202 Accepted}.</li>
 * </ul>
 */
public final class McpHttpServer implements Closeable {

    public static final String SESSION_HEADER = "Mcp-Session-Id";
    public static final String PROTOCOL_VERSION_HEADER = "MCP-Protocol-Version";
    public static final String MCP_PATH = "/mcp";
    public static final String SSE_PATH = "/sse";
    public static final String MESSAGE_PATH = "/message";
    public static final String MCP_SSE_PATH = "/mcp/sse";
    public static final String MCP_MESSAGE_PATH = "/mcp/message";
    public static final String HEALTH_PATH = "/health";

    private static final long KEEPALIVE_MILLIS = 15_000L;
    private static final int MAX_HELD_NOTIFICATIONS = 256;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final JsonNode END = JsonUtils.standardMapper().createObjectNode();

    /** Factory creating one MCP session engine bound to the given outbound message sink. */
    @FunctionalInterface
    public interface SessionEngineFactory {
        McpHttpSubagentHost.Engine open(McpStdioCommand.Outbound sink) throws Exception;
    }

    private final ObjectMapper om = JsonUtils.standardMapper();
    private final String host;
    private final int requestedPort;
    private final boolean loopbackOnly;
    private final byte[] bearerTokenBytes;
    private final int maxSessions;
    private final long idleTimeoutMs;
    private final SessionEngineFactory engineFactory;
    private final java.util.function.Supplier<HarnessRuntimeService> harnessRuntimeFactory;

    private final Map<String, StreamableSession> streamableSessions = new ConcurrentHashMap<>();
    private final Map<String, LegacySseSession> legacySessions = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong lastActivityMs = new AtomicLong(System.currentTimeMillis());
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final Object harnessLock = new Object();

    private volatile HarnessRuntimeService harnessRuntime;
    private volatile HarnessHttpRouter harnessRouter;
    private volatile HttpServer server;
    private volatile ExecutorService executor;
    private volatile ScheduledExecutorService idleScheduler;
    private volatile int boundPort;

    public McpHttpServer(
            String host,
            int port,
            String bearerToken,
            int maxSessions,
            long idleTimeoutMs,
            SessionEngineFactory engineFactory) {
        this(host, port, bearerToken, maxSessions, idleTimeoutMs, engineFactory, null);
    }

    public McpHttpServer(
            String host,
            int port,
            String bearerToken,
            int maxSessions,
            long idleTimeoutMs,
            SessionEngineFactory engineFactory,
            java.util.function.Supplier<HarnessRuntimeService> harnessRuntimeFactory) {
        this.host = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        this.requestedPort = port;
        this.loopbackOnly = isLoopbackHost(this.host);
        this.bearerTokenBytes = (bearerToken != null && !bearerToken.isBlank())
                ? bearerToken.trim().getBytes(StandardCharsets.UTF_8) : null;
        this.maxSessions = Math.max(0, maxSessions);
        this.idleTimeoutMs = Math.max(0L, idleTimeoutMs);
        this.engineFactory = engineFactory;
        this.harnessRuntimeFactory = harnessRuntimeFactory;
    }

    /** Builds a workspace-backed MCP HTTP server using Kompile's standard CLI MCP engine and /v1 Harness API. */
    public static McpHttpServer forWorkspace(
            String host,
            int port,
            Path workingDir,
            String profile,
            String schemaLevel,
            String baseUrl,
            String graphUrl,
            String bearerToken,
            int maxSessions,
            long idleTimeoutMs) {
        Path normalized = workingDir.toAbsolutePath().normalize();
        return new McpHttpServer(host, port, bearerToken, maxSessions, idleTimeoutMs,
                sink -> McpStdioCommand.openHttpEngine(
                        normalized, profile, schemaLevel, baseUrl, graphUrl, sink),
                () -> HarnessRuntimeService.forWorkspace(normalized, baseUrl, null));
    }

    /** Binds the HTTP socket and starts accepting MCP connections. */
    public void start() throws IOException {
        InetAddress bindAddr = InetAddress.getByName(host);
        HttpServer httpServer = HttpServer.create(new InetSocketAddress(bindAddr, requestedPort), 0);
        AtomicInteger threads = new AtomicInteger();
        ExecutorService exec = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kompile-mcp-http-" + threads.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
        httpServer.setExecutor(exec);
        httpServer.createContext(MCP_PATH, this::handleStreamableOrAlias);
        httpServer.createContext(MCP_SSE_PATH, this::handleMcpSseAlias);
        httpServer.createContext(MCP_MESSAGE_PATH, this::handleLegacyMessage);
        httpServer.createContext(SSE_PATH, ex -> handleLegacySse(ex, MESSAGE_PATH));
        httpServer.createContext(MESSAGE_PATH, this::handleLegacyMessage);
        httpServer.createContext(HEALTH_PATH, this::handleHealth);
        if (harnessRuntimeFactory != null) {
            httpServer.createContext(HarnessHttpRouter.API_PREFIX, this::handleHarnessApi);
        }
        httpServer.start();

        this.server = httpServer;
        this.executor = exec;
        this.boundPort = httpServer.getAddress().getPort();
        this.lastActivityMs.set(System.currentTimeMillis());

        if (idleTimeoutMs > 0) {
            ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "kompile-mcp-http-idle");
                t.setDaemon(true);
                return t;
            });
            long periodMs = Math.min(30_000L, Math.max(1_000L, idleTimeoutMs / 2));
            sched.scheduleAtFixedRate(this::checkIdleTimeout, periodMs, periodMs, TimeUnit.MILLISECONDS);
            this.idleScheduler = sched;
        }
    }

    /** Blocks until {@link #close()} is called or the configured idle timeout triggers. */
    public void awaitShutdown() throws InterruptedException {
        stopped.await();
    }

    public int port() {
        return boundPort;
    }

    public String host() {
        return host;
    }

    public String baseUrl() {
        String displayHost = host.contains(":") ? "[" + host + "]" : host;
        return "http://" + displayHost + ":" + boundPort;
    }

    public String mcpUrl() {
        return baseUrl() + MCP_PATH;
    }

    public String sseUrl() {
        return baseUrl() + SSE_PATH;
    }

    public String healthUrl() {
        return baseUrl() + HEALTH_PATH;
    }

    public String harnessApiUrl() {
        return baseUrl() + HarnessHttpRouter.API_PREFIX;
    }

    private void handleHarnessApi(HttpExchange exchange) {
        HarnessHttpRouter router = getOrCreateHarnessRouter();
        if (router == null) {
            try {
                status(exchange, 404);
            } catch (IOException ignored) {
            } finally {
                exchange.close();
            }
            return;
        }
        router.handle(exchange);
    }

    private HarnessHttpRouter getOrCreateHarnessRouter() {
        HarnessHttpRouter existing = harnessRouter;
        if (existing != null) return existing;
        if (harnessRuntimeFactory == null) return null;
        synchronized (harnessLock) {
            if (harnessRouter != null) return harnessRouter;
            HarnessRuntimeService rt = harnessRuntimeFactory.get();
            if (rt == null) return null;
            this.harnessRuntime = rt;
            this.harnessRouter = new HarnessHttpRouter(rt, this::authorizeAndCheckOrigin, this::touchActivity);
            return this.harnessRouter;
        }
    }

    public int activeSessionCount() {
        return streamableSessions.size() + legacySessions.size();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        ScheduledExecutorService sched = idleScheduler;
        if (sched != null) sched.shutdownNow();
        HttpServer s = server;
        if (s != null) s.stop(0);
        for (StreamableSession session : streamableSessions.values()) session.close();
        streamableSessions.clear();
        for (LegacySseSession session : legacySessions.values()) session.close();
        legacySessions.clear();
        HarnessRuntimeService rt = harnessRuntime;
        if (rt != null) rt.close();
        ExecutorService exec = executor;
        if (exec != null) exec.shutdownNow();
        stopped.countDown();
    }

    private void checkIdleTimeout() {
        if (closed.get() || activeSessionCount() > 0) return;
        long idle = System.currentTimeMillis() - lastActivityMs.get();
        if (idle >= idleTimeoutMs) {
            System.err.println("[MCP] Idle timeout reached (" + (idle / 1000) + "s with 0 sessions) — shutting down.");
            close();
        }
    }

    private void touchActivity() {
        lastActivityMs.set(System.currentTimeMillis());
    }

    // ── HTTP dispatch ───────────────────────────────────────────────────────

    private void handleHealth(HttpExchange exchange) {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                status(exchange, 405);
                return;
            }
            ObjectNode body = om.createObjectNode();
            body.put("status", "ok");
            body.put("transport", "mcp-http");
            body.put("activeSessions", activeSessionCount());
            ObjectNode endpoints = body.putObject("endpoints");
            endpoints.put("streamableHttp", MCP_PATH);
            endpoints.put("legacySse", SSE_PATH);
            endpoints.put("legacyMessage", MESSAGE_PATH);
            if (harnessRuntimeFactory != null) {
                endpoints.put("harnessApi", HarnessHttpRouter.API_PREFIX);
            }
            json(exchange, 200, body);
        } catch (IOException ignored) {
            // Client disconnected.
        } finally {
            exchange.close();
        }
    }

    private void handleStreamableOrAlias(HttpExchange exchange) {
        String path = exchange.getRequestURI().getPath();
        if (MCP_SSE_PATH.equals(path)) {
            handleMcpSseAlias(exchange);
            return;
        }
        if (MCP_MESSAGE_PATH.equals(path)) {
            handleLegacyMessage(exchange);
            return;
        }
        if (!MCP_PATH.equals(path)) {
            try {
                status(exchange, 404);
            } catch (IOException ignored) {
            } finally {
                exchange.close();
            }
            return;
        }
        handleStreamable(exchange);
    }

    private void handleMcpSseAlias(HttpExchange exchange) {
        // Dual-mode compatibility matching kompile-app-mcp (/mcp/sse):
        // - GET without Mcp-Session-Id -> Legacy SSE (2024-11-05)
        // - POST / DELETE / GET with Mcp-Session-Id -> Streamable HTTP (2025-03-26)
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            String sid = exchange.getRequestHeaders().getFirst(SESSION_HEADER);
            if (sid == null || sid.isBlank()) {
                handleLegacySse(exchange, MCP_MESSAGE_PATH);
                return;
            }
        }
        handleStreamable(exchange);
    }

    private void handleStreamable(HttpExchange exchange) {
        try {
            if (!authorizeAndCheckOrigin(exchange)) return;
            touchActivity();
            switch (exchange.getRequestMethod().toUpperCase(Locale.ROOT)) {
                case "POST" -> handleStreamablePost(exchange);
                case "GET" -> {
                    StreamableSession session = requireStreamableSession(exchange);
                    if (session != null) session.stream(exchange);
                }
                case "DELETE" -> {
                    StreamableSession session = requireStreamableSession(exchange);
                    if (session != null) {
                        session.close();
                        status(exchange, 204);
                    }
                }
                default -> {
                    exchange.getResponseHeaders().set("Allow", "GET, POST, DELETE");
                    status(exchange, 405);
                }
            }
        } catch (IOException ignored) {
            // Client disconnected mid-response.
        } catch (RuntimeException e) {
            System.err.println("[MCP] Streamable HTTP request failed: " + e.getMessage());
        } finally {
            exchange.close();
        }
    }

    private void handleStreamablePost(HttpExchange exchange) throws IOException {
        JsonNode message;
        try {
            message = om.readTree(exchange.getRequestBody());
        } catch (IOException e) {
            json(exchange, 400, rpcError(null, -32700, "Parse error"));
            return;
        }
        if (message == null || !message.isObject()) {
            json(exchange, 400, rpcError(null, -32600, "Expected one JSON-RPC object"));
            return;
        }

        String method = message.path("method").asText("");
        if ("initialize".equals(method)) {
            if (maxSessions > 0 && activeSessionCount() >= maxSessions) {
                json(exchange, 503, rpcError(message.get("id"), -32000, "Max sessions reached"));
                return;
            }
            StreamableSession session = openStreamableSession();
            if (session == null) {
                json(exchange, 500, rpcError(message.get("id"), -32603, "Could not start MCP session"));
                return;
            }
            exchange.getResponseHeaders().set(SESSION_HEADER, session.id);
            boolean sseOnly = prefersSseOnly(exchange.getRequestHeaders().getFirst("Accept"));
            session.request(exchange, message, sseOnly);
            return;
        }

        StreamableSession session = requireStreamableSession(exchange);
        if (session == null) return;

        if (!message.has("id") || message.get("id").isNull() || method.isEmpty()) {
            // Notification or client response to a server request.
            session.engine.dispatch(message);
            status(exchange, 202);
            return;
        }

        String accept = exchange.getRequestHeaders().getFirst("Accept");
        boolean streamCall = ("tools/call".equals(method) && acceptsEventStream(accept))
                || prefersSseOnly(accept);
        session.request(exchange, message, streamCall);
    }

    private void handleLegacySse(HttpExchange exchange, String messageEndpoint) {
        try {
            if (!authorizeAndCheckOrigin(exchange)) return;
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                status(exchange, 405);
                return;
            }
            if (maxSessions > 0 && activeSessionCount() >= maxSessions) {
                status(exchange, 503);
                return;
            }
            touchActivity();
            LegacySseSession session = openLegacySession();
            if (session == null) {
                status(exchange, 500);
                return;
            }
            try {
                session.streamTo(exchange, messageEndpoint + "?sessionId=" + session.id);
            } finally {
                session.close();
            }
        } catch (IOException ignored) {
            // Client disconnected.
        } catch (RuntimeException e) {
            System.err.println("[MCP] Legacy SSE stream failed: " + e.getMessage());
        } finally {
            exchange.close();
        }
    }

    private void handleLegacyMessage(HttpExchange exchange) {
        try {
            if (!authorizeAndCheckOrigin(exchange)) return;
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "POST");
                status(exchange, 405);
                return;
            }
            touchActivity();
            String sessionId = queryParam(exchange.getRequestURI().getRawQuery(), "sessionId");
            if (sessionId == null || sessionId.isBlank()) {
                json(exchange, 400, rpcError(null, -32600, "Missing sessionId query parameter"));
                return;
            }
            LegacySseSession session = legacySessions.get(sessionId.trim());
            if (session == null || session.closed) {
                status(exchange, 404);
                return;
            }
            JsonNode message;
            try {
                message = om.readTree(exchange.getRequestBody());
            } catch (IOException e) {
                json(exchange, 400, rpcError(null, -32700, "Parse error"));
                return;
            }
            if (message == null || !message.isObject()) {
                json(exchange, 400, rpcError(null, -32600, "Expected one JSON-RPC object"));
                return;
            }
            session.engine.dispatch(message);
            status(exchange, 202);
        } catch (IOException ignored) {
            // Client disconnected.
        } catch (RuntimeException e) {
            System.err.println("[MCP] Legacy SSE message dispatch failed: " + e.getMessage());
        } finally {
            exchange.close();
        }
    }

    // ── Auth, origin & helpers ──────────────────────────────────────────────

    private boolean authorizeAndCheckOrigin(HttpExchange exchange) throws IOException {
        if (loopbackOnly && !McpHttpSubagentHost.loopbackOrigin(exchange.getRequestHeaders().getFirst("Origin"))) {
            status(exchange, 403);
            return false;
        }
        if (bearerTokenBytes != null) {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (auth == null || !auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                status(exchange, 401);
                return false;
            }
            byte[] presented = auth.substring(7).trim().getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(presented, bearerTokenBytes)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer");
                status(exchange, 401);
                return false;
            }
        }
        return true;
    }

    private StreamableSession requireStreamableSession(HttpExchange exchange) throws IOException {
        String id = exchange.getRequestHeaders().getFirst(SESSION_HEADER);
        if (id == null || id.isBlank()) {
            json(exchange, 400, rpcError(null, -32600, "Missing " + SESSION_HEADER));
            return null;
        }
        StreamableSession session = streamableSessions.get(id.trim());
        if (session == null || session.closed) {
            status(exchange, 404);
            return null;
        }
        return session;
    }

    private StreamableSession openStreamableSession() {
        StreamableSession session = new StreamableSession(randomId());
        try {
            session.engine = engineFactory.open(session);
        } catch (Exception e) {
            System.err.println("[MCP] Failed to start session engine: " + e.getMessage());
            return null;
        }
        streamableSessions.put(session.id, session);
        if (closed.get()) {
            session.close();
            return null;
        }
        return session;
    }

    private LegacySseSession openLegacySession() {
        LegacySseSession session = new LegacySseSession(randomId());
        try {
            session.engine = engineFactory.open(session);
        } catch (Exception e) {
            System.err.println("[MCP] Failed to start legacy SSE session engine: " + e.getMessage());
            return null;
        }
        legacySessions.put(session.id, session);
        if (closed.get()) {
            session.close();
            return null;
        }
        return session;
    }

    static boolean acceptsEventStream(String acceptHeader) {
        return acceptHeader != null && acceptHeader.toLowerCase(Locale.ROOT).contains("text/event-stream");
    }

    static boolean prefersSseOnly(String acceptHeader) {
        if (acceptHeader == null) return false;
        String lower = acceptHeader.toLowerCase(Locale.ROOT);
        return lower.contains("text/event-stream")
                && !lower.contains("application/json")
                && !lower.contains("*/*");
    }

    public static boolean isLoopbackHost(String host) {
        if (host == null || host.isBlank()) return true;
        String h = host.trim().toLowerCase(Locale.ROOT);
        return "localhost".equals(h) || "127.0.0.1".equals(h) || "::1".equals(h) || "[::1]".equals(h)
                || h.startsWith("127.");
    }

    private static String queryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isBlank()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            if (key.equals(k)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private ObjectNode rpcError(JsonNode id, int code, String text) {
        ObjectNode response = om.createObjectNode();
        response.put("jsonrpc", "2.0");
        if (id != null) response.set("id", id);
        else response.putNull("id");
        response.putObject("error").put("code", code).put("message", text);
        return response;
    }

    private void json(HttpExchange exchange, int code, JsonNode body) throws IOException {
        byte[] bytes = om.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void status(HttpExchange exchange, int code) throws IOException {
        exchange.sendResponseHeaders(code, -1);
    }

    private static String randomId() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // ── Streamable HTTP session ─────────────────────────────────────────────

    private final class StreamableSession implements McpStdioCommand.Outbound {
        final String id;
        volatile McpHttpSubagentHost.Engine engine;
        final Map<String, Exchange> pending = new ConcurrentHashMap<>();
        final Map<String, Exchange> progress = new ConcurrentHashMap<>();
        final Deque<JsonNode> held = new ArrayDeque<>();
        Exchange stream;
        volatile boolean closed;

        StreamableSession(String id) {
            this.id = id;
        }

        @Override
        public void send(JsonNode message) {
            touchActivity();
            if (message.has("id") && (message.has("result") || message.has("error"))) {
                Exchange waiting = pending.remove(McpStdioCommand.callKey(message.get("id")));
                if (waiting != null) waiting.finish(message);
                return;
            }
            if ("notifications/progress".equals(message.path("method").asText(""))) {
                Exchange call = progress.get(message.path("params").path("progressToken").asText(""));
                if (call != null) {
                    call.event(message);
                    return;
                }
            }
            synchronized (this) {
                if (stream != null) {
                    stream.event(message);
                } else {
                    if (held.size() >= MAX_HELD_NOTIFICATIONS) held.removeFirst();
                    held.addLast(message);
                }
            }
        }

        void request(HttpExchange http, JsonNode message, boolean streamed) throws IOException {
            String key = McpStdioCommand.callKey(message.get("id"));
            Exchange exchange = new Exchange();
            String progressToken = message.path("params").path("_meta").path("progressToken").asText("");
            if (key != null) pending.put(key, exchange);
            if (streamed && !progressToken.isEmpty()) progress.put(progressToken, exchange);
            try {
                engine.dispatch(message);
                if (streamed) {
                    if (!exchange.streamTo(http)) cancel(message.get("id"));
                } else {
                    JsonNode response = exchange.awaitResponse();
                    if (response == null) {
                        json(http, 503, rpcError(message.get("id"), -32603, "Session ended"));
                    } else {
                        String version = response.path("result").path("protocolVersion").asText("");
                        if (!version.isEmpty()) {
                            http.getResponseHeaders().set(PROTOCOL_VERSION_HEADER, version);
                        }
                        json(http, 200, response);
                    }
                }
            } finally {
                if (key != null) pending.remove(key, exchange);
                if (!progressToken.isEmpty()) progress.remove(progressToken, exchange);
            }
        }

        void stream(HttpExchange http) throws IOException {
            Exchange exchange = new Exchange();
            synchronized (this) {
                if (stream != null) {
                    status(http, 409);
                    return;
                }
                stream = exchange;
                while (!held.isEmpty()) exchange.event(held.removeFirst());
            }
            try {
                exchange.streamTo(http);
            } finally {
                synchronized (this) {
                    if (stream == exchange) stream = null;
                }
            }
        }

        private void cancel(JsonNode requestId) {
            if (closed || requestId == null) return;
            ObjectNode cancelled = om.createObjectNode();
            cancelled.put("jsonrpc", "2.0");
            cancelled.put("method", "notifications/cancelled");
            ObjectNode params = cancelled.putObject("params");
            params.set("requestId", requestId);
            params.put("reason", "client disconnected");
            engine.dispatch(cancelled);
        }

        void close() {
            if (closed) return;
            closed = true;
            streamableSessions.remove(id, this);
            for (Exchange waiting : pending.values()) waiting.finish(null);
            pending.clear();
            Exchange open;
            synchronized (this) {
                open = stream;
                held.clear();
            }
            if (open != null) open.finish(null);
            McpHttpSubagentHost.Engine started = engine;
            if (started != null) started.close();
        }
    }

    // ── Legacy HTTP+SSE session (2024-11-05) ────────────────────────────────

    private final class LegacySseSession implements McpStdioCommand.Outbound {
        final String id;
        volatile McpHttpSubagentHost.Engine engine;
        final BlockingQueue<JsonNode> outbound = new LinkedBlockingQueue<>();
        volatile boolean closed;

        LegacySseSession(String id) {
            this.id = id;
        }

        @Override
        public void send(JsonNode message) {
            touchActivity();
            if (!closed) outbound.add(message);
        }

        void streamTo(HttpExchange http, String endpointUri) throws IOException {
            http.getResponseHeaders().set("Content-Type", "text/event-stream");
            http.getResponseHeaders().set("Cache-Control", "no-cache");
            http.sendResponseHeaders(200, 0);
            OutputStream out = http.getResponseBody();
            out.write(("event: endpoint\ndata: " + endpointUri + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                while (!closed) {
                    JsonNode next = outbound.poll(KEEPALIVE_MILLIS, TimeUnit.MILLISECONDS);
                    if (next == null) {
                        out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    } else if (next == END) {
                        return;
                    } else {
                        out.write(("event: message\ndata: " + om.writeValueAsString(next) + "\n\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            legacySessions.remove(id, this);
            outbound.add(END);
            McpHttpSubagentHost.Engine started = engine;
            if (started != null) started.close();
        }
    }

    // ── Single-exchange SSE / JSON waiter ───────────────────────────────────

    private final class Exchange {
        private final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        private volatile JsonNode response;

        void event(JsonNode message) {
            events.add(message);
        }

        void finish(JsonNode message) {
            response = message;
            events.add(END);
        }

        JsonNode awaitResponse() {
            try {
                while (true) {
                    if (events.take() == END) return response;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        boolean streamTo(HttpExchange http) {
            try {
                http.getResponseHeaders().set("Content-Type", "text/event-stream");
                http.getResponseHeaders().set("Cache-Control", "no-cache");
                http.sendResponseHeaders(200, 0);
                OutputStream out = http.getResponseBody();
                while (true) {
                    JsonNode next = events.poll(KEEPALIVE_MILLIS, TimeUnit.MILLISECONDS);
                    if (next == null) {
                        out.write(": keepalive\n\n".getBytes(StandardCharsets.UTF_8));
                    } else if (next == END) {
                        if (response != null) writeEvent(out, response);
                        out.flush();
                        return true;
                    } else {
                        writeEvent(out, next);
                    }
                    out.flush();
                }
            } catch (IOException e) {
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return true;
            }
        }

        private void writeEvent(OutputStream out, JsonNode message) throws IOException {
            out.write(("event: message\ndata: " + om.writeValueAsString(message) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }
}
