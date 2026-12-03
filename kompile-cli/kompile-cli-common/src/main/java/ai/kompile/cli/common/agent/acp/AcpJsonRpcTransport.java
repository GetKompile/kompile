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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bidirectional newline-delimited JSON-RPC 2.0 transport for Agent Client Protocol (ACP) v1.
 *
 * <p>Shared by both Kompile's generic ACP client ({@link AcpClientSession}) and Kompile's
 * ACP agent server ({@code KompileAcpServer}). Every malformed JSON line or invalid JSON-RPC
 * frame produces an explicit JSON-RPC error response (never silently dropped).
 */
public final class AcpJsonRpcTransport implements AutoCloseable {

    public static final long MAX_FRAME_CHARS = 8L * 1024 * 1024;

    @FunctionalInterface
    public interface RequestHandler {
        void handle(JsonNode id, String method, JsonNode params);
    }

    @FunctionalInterface
    public interface NotificationHandler {
        void handle(String method, JsonNode params);
    }

    public static final class RpcException extends IOException {
        private final int code;
        private final JsonNode data;

        public RpcException(int code, String message) {
            this(code, message, null);
        }

        public RpcException(int code, String message, JsonNode data) {
            super(message == null ? "JSON-RPC error " + code : message);
            this.code = code;
            this.data = data;
        }

        public int code() {
            return code;
        }

        public JsonNode data() {
            return data;
        }
    }

    private final ObjectMapper mapper;
    private final Reader reader;
    private final BufferedWriter writer;
    private final Object writeLock = new Object();
    private final AtomicLong nextId = new AtomicLong(1);
    private final ConcurrentHashMap<String, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final RequestHandler requestHandler;
    private final NotificationHandler notificationHandler;
    private final Runnable onClose;
    private final boolean respondToParseErrors;
    private final ExecutorService dispatchExecutor;
    private final Thread readerThread;

    public AcpJsonRpcTransport(
            ObjectMapper mapper,
            InputStream input,
            OutputStream output,
            RequestHandler requestHandler,
            NotificationHandler notificationHandler,
            Runnable onClose,
            boolean respondToParseErrors,
            String threadNamePrefix) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.reader = new InputStreamReader(Objects.requireNonNull(input, "input"), StandardCharsets.UTF_8);
        this.writer = new BufferedWriter(
                new OutputStreamWriter(Objects.requireNonNull(output, "output"), StandardCharsets.UTF_8));
        this.requestHandler = requestHandler;
        this.notificationHandler = notificationHandler;
        this.onClose = onClose;
        this.respondToParseErrors = respondToParseErrors;
        String prefix = (threadNamePrefix == null || threadNamePrefix.isBlank()) ? "acp-rpc" : threadNamePrefix;
        this.dispatchExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, prefix + "-dispatch");
            t.setDaemon(true);
            return t;
        });
        this.readerThread = new Thread(this::readLoop, prefix + "-reader");
        this.readerThread.setDaemon(true);
    }

    public void start() {
        readerThread.start();
    }

    /** Block until the reader thread exits (EOF or close). */
    public void awaitCompletion() throws InterruptedException {
        readerThread.join();
    }

    public boolean isClosed() {
        return closed.get();
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    /** Send a JSON-RPC request and return a future for its {@code result} node. */
    public CompletableFuture<JsonNode> sendRequestAsync(String method, ObjectNode params) throws IOException {
        if (closed.get()) {
            throw new IOException("ACP transport is closed");
        }
        long id = nextId.getAndIncrement();
        String key = Long.toString(id);
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        pending.put(key, future);
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        if (params != null) {
            message.set("params", params);
        }
        try {
            writeFrame(message);
        } catch (IOException e) {
            pending.remove(key);
            future.completeExceptionally(e);
            throw e;
        }
        return future;
    }

    /** Send a JSON-RPC request and wait synchronously (timeoutMs <= 0 means unlimited). */
    public JsonNode sendRequest(String method, ObjectNode params, long timeoutMs)
            throws IOException, TimeoutException, InterruptedException {
        CompletableFuture<JsonNode> future = sendRequestAsync(method, params);
        try {
            return timeoutMs > 0 ? future.get(timeoutMs, TimeUnit.MILLISECONDS) : future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException(cause == null ? e.getMessage() : cause.getMessage(), cause);
        }
    }

    /** Send a JSON-RPC notification (no id, no response expected). */
    public void sendNotification(String method, ObjectNode params) throws IOException {
        if (closed.get()) {
            throw new IOException("ACP transport is closed");
        }
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        if (params != null) {
            message.set("params", params);
        }
        writeFrame(message);
    }

    /** Send a JSON-RPC success response for an incoming request id. */
    public void sendResult(JsonNode id, JsonNode result) throws IOException {
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.set("id", id == null ? NullNode.getInstance() : id);
        message.set("result", result == null ? mapper.createObjectNode() : result);
        writeFrame(message);
    }

    /** Send a JSON-RPC error response for an incoming request id (or null id on parse error). */
    public void sendError(JsonNode id, int code, String errorMessage) throws IOException {
        sendError(id, code, errorMessage, null);
    }

    public void sendError(JsonNode id, int code, String errorMessage, JsonNode data) throws IOException {
        ObjectNode message = mapper.createObjectNode();
        message.put("jsonrpc", "2.0");
        message.set("id", id == null ? NullNode.getInstance() : id);
        ObjectNode error = message.putObject("error");
        error.put("code", code);
        error.put("message", errorMessage == null ? "JSON-RPC error " + code : errorMessage);
        if (data != null && !data.isMissingNode() && !data.isNull()) {
            error.set("data", data);
        }
        writeFrame(message);
    }

    private void writeFrame(ObjectNode message) throws IOException {
        String serialized = mapper.writeValueAsString(message);
        synchronized (writeLock) {
            if (closed.get()) {
                throw new IOException("ACP transport is closed");
            }
            writer.write(serialized);
            writer.write('\n');
            writer.flush();
        }
    }

    private void readLoop() {
        StringBuilder line = new StringBuilder();
        try {
            int ch;
            while (!closed.get() && (ch = reader.read()) != -1) {
                if (ch == '\r') continue;
                if (ch == '\n') {
                    String frame = line.toString();
                    line.setLength(0);
                    handleLine(frame);
                    continue;
                }
                if (line.length() >= MAX_FRAME_CHARS) {
                    line.setLength(0);
                    if (respondToParseErrors) {
                        safeSendError(NullNode.getInstance(), AcpProtocol.ERR_INVALID_REQUEST,
                                "JSON-RPC frame exceeds " + MAX_FRAME_CHARS + " characters");
                    }
                    // Skip remaining characters until newline
                    while ((ch = reader.read()) != -1 && ch != '\n') {
                        // drain oversized line
                    }
                    continue;
                }
                line.append((char) ch);
            }
            if (line.length() > 0 && !closed.get()) {
                handleLine(line.toString());
            }
        } catch (IOException ignored) {
            // Stream closed or broken pipe.
        } finally {
            closeInternal(new IOException("ACP transport closed"));
        }
    }

    private void handleLine(String raw) {
        if (raw == null || raw.isBlank()) return;
        JsonNode message;
        try {
            message = mapper.readTree(raw);
        } catch (Exception e) {
            if (respondToParseErrors) {
                safeSendError(NullNode.getInstance(), AcpProtocol.ERR_PARSE,
                        "Parse error: " + e.getMessage());
            }
            return;
        }
        if (message == null || !message.isObject()) {
            if (respondToParseErrors) {
                safeSendError(NullNode.getInstance(), AcpProtocol.ERR_INVALID_REQUEST,
                        "Invalid JSON-RPC request: expected JSON object");
            }
            return;
        }
        boolean hasMethod = message.has("method") && message.get("method").isTextual();
        boolean hasId = message.has("id") && !message.get("id").isNull();
        if (hasMethod) {
            String method = message.get("method").asText();
            JsonNode params = message.path("params");
            if (hasId) {
                JsonNode id = message.get("id");
                if (requestHandler == null) {
                    safeSendError(id, AcpProtocol.ERR_METHOD_NOT_FOUND, "Method not supported: " + method);
                    return;
                }
                dispatchExecutor.submit(() -> {
                    try {
                        requestHandler.handle(id, method, params);
                    } catch (Throwable t) {
                        safeSendError(id, AcpProtocol.ERR_INTERNAL,
                                t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                    }
                });
            } else if (notificationHandler != null) {
                // Notifications are delivered in arrival order on the reader thread
                // so streaming chunks stay strictly ordered.
                try {
                    notificationHandler.handle(method, params);
                } catch (Throwable ignored) {
                    // Never allow a notification callback exception to kill the reader loop.
                }
            }
            return;
        }
        if (hasId && (message.has("result") || message.has("error"))) {
            String key = idKey(message.get("id"));
            CompletableFuture<JsonNode> future = pending.remove(key);
            if (future != null) {
                if (message.has("error") && !message.get("error").isNull()) {
                    JsonNode err = message.get("error");
                    int code = err.path("code").asInt(AcpProtocol.ERR_INTERNAL);
                    String msg = err.path("message").asText("JSON-RPC error " + code);
                    future.completeExceptionally(new RpcException(code, msg, err.get("data")));
                } else {
                    future.complete(message.path("result"));
                }
            }
            return;
        }
        if (respondToParseErrors) {
            safeSendError(message.has("id") ? message.get("id") : NullNode.getInstance(),
                    AcpProtocol.ERR_INVALID_REQUEST,
                    "Invalid JSON-RPC frame: missing 'method', 'result', or 'error'");
        }
    }

    private void safeSendError(JsonNode id, int code, String message) {
        try {
            sendError(id, code, message);
        } catch (IOException ignored) {
            // Stream already closed.
        }
    }

    private static String idKey(JsonNode id) {
        return id.isTextual() ? id.asText() : id.toString();
    }

    @Override
    public void close() {
        closeInternal(new IOException("ACP transport closed"));
    }

    private void closeInternal(IOException reason) {
        if (!closed.compareAndSet(false, true)) return;
        for (CompletableFuture<JsonNode> f : pending.values()) {
            f.completeExceptionally(reason);
        }
        pending.clear();
        try {
            synchronized (writeLock) {
                writer.close();
            }
        } catch (IOException ignored) {
        }
        try {
            reader.close();
        } catch (IOException ignored) {
        }
        dispatchExecutor.shutdownNow();
        if (onClose != null) {
            try {
                onClose.run();
            } catch (Throwable ignored) {
            }
        }
    }
}
