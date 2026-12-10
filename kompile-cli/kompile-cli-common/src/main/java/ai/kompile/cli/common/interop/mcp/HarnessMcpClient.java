/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.interop.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reusable, zero-Spring MCP stdio client shared by all Kompile sub-applications
 * (Contextual Intelligence, Coding Tools, Crawl Manager, etc.) to invoke tools exposed
 * by the local {@code kompile mcp-stdio} CLI harness.
 *
 * <p>Manages a per-workspace pool of long-lived {@code kompile mcp-stdio --work-dir <dir> --profile full}
 * child processes, automatically evicts dead sessions, and unwraps Kompile's
 * {@code McpToolResultSerializer} wire envelopes ({@code "title\n{json}"} and
 * {@code structuredContent: { title?, output, metadata }}).</p>
 */
public class HarnessMcpClient implements Closeable {

    private static final Logger log = LoggerFactory.getLogger(HarnessMcpClient.class);

    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(45);

    @FunctionalInterface
    public interface ToolInvoker {
        McpToolResponse invoke(Path workDir, String toolName, Map<String, Object> arguments, Duration timeout)
                throws IOException;
    }

    public record McpToolResponse(
            boolean ok,
            JsonNode data,
            String rawText,
            String error
    ) {
        public static McpToolResponse success(JsonNode data, String rawText) {
            return new McpToolResponse(true, data, rawText, null);
        }

        public static McpToolResponse failure(String error, String rawText) {
            return new McpToolResponse(false, null, rawText, error);
        }
    }

    private final ObjectMapper objectMapper;
    private final ToolInvoker invoker;
    private final Path resolvedBinary;
    private final String clientName;
    private final Map<Path, StdioMcpSession> sessions = new ConcurrentHashMap<>();

    public HarnessMcpClient(ObjectMapper objectMapper, String clientName) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.clientName = (clientName != null && !clientName.isBlank()) ? clientName : "kompile-subapp";
        this.resolvedBinary = resolveKompileBinary();
        this.invoker = this::invokeViaStdio;
    }

    public HarnessMcpClient(ObjectMapper objectMapper, ToolInvoker invoker, Path resolvedBinary) {
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.clientName = "kompile-subapp-test";
        this.invoker = invoker != null ? invoker : this::invokeViaStdio;
        this.resolvedBinary = resolvedBinary;
    }

    public boolean isHarnessAvailable() {
        return resolvedBinary != null && Files.isExecutable(resolvedBinary);
    }

    public String getHarnessBinaryPath() {
        return resolvedBinary != null ? resolvedBinary.toString() : null;
    }

    public boolean hasActiveSession(Path workDir) {
        if (workDir == null) {
            return false;
        }
        StdioMcpSession session = sessions.get(workDir.toAbsolutePath().normalize());
        return session != null && session.isAlive();
    }

    public McpToolResponse callTool(Path workDir, String toolName, Map<String, Object> arguments)
            throws IOException {
        return callTool(workDir, toolName, arguments, DEFAULT_TIMEOUT);
    }

    public McpToolResponse callTool(Path workDir, String toolName, Map<String, Object> arguments, Duration timeout)
            throws IOException {
        Path normalized = workDir.toAbsolutePath().normalize();
        Files.createDirectories(normalized);
        Duration effectiveTimeout = timeout != null && !timeout.isNegative() && !timeout.isZero()
                ? timeout
                : DEFAULT_TIMEOUT;
        return invoker.invoke(normalized, toolName, arguments != null ? arguments : Map.of(), effectiveTimeout);
    }

    private McpToolResponse invokeViaStdio(Path workDir, String toolName, Map<String, Object> arguments, Duration timeout)
            throws IOException {
        if (!isHarnessAvailable()) {
            return McpToolResponse.failure(
                    "Kompile CLI harness not found (checked ~/.kompile/bin/kompile and PATH)",
                    null);
        }
        StdioMcpSession session = getOrCreateSession(workDir);
        try {
            return session.callTool(toolName, arguments, timeout);
        } catch (IOException e) {
            if (!session.isAlive()) {
                sessions.remove(workDir, session);
                session.closeQuietly();
            }
            throw e;
        }
    }

    private StdioMcpSession getOrCreateSession(Path workDir) throws IOException {
        StdioMcpSession existing = sessions.get(workDir);
        if (existing != null && existing.isAlive()) {
            return existing;
        }
        synchronized (sessions) {
            existing = sessions.get(workDir);
            if (existing != null && existing.isAlive()) {
                return existing;
            }
            if (existing != null) {
                existing.closeQuietly();
            }
            StdioMcpSession created = new StdioMcpSession(resolvedBinary, workDir, clientName, objectMapper);
            created.startAndInitialize();
            sessions.put(workDir, created);
            return created;
        }
    }

    @Override
    public void close() {
        for (Map.Entry<Path, StdioMcpSession> entry : sessions.entrySet()) {
            entry.getValue().closeQuietly();
        }
        sessions.clear();
    }

    /**
     * Extracts structured JSON from a Kompile MCP {@code tools/call} result, unwrapping both
     * {@code McpToolResultSerializer}'s {@code {title?, output, metadata}} {@code structuredContent}
     * envelope and {@code "title\n{json}"} text payloads.
     */
    public static JsonNode extractPayload(JsonNode result, String rawText, ObjectMapper mapper) {
        if (result != null && result.has("structuredContent") && !result.get("structuredContent").isNull()) {
            JsonNode sc = result.get("structuredContent");
            if (isKompileToolResultEnvelope(sc)) {
                String outText = sc.path("output").asText("");
                JsonNode parsedOut = parseJsonOrTitlePrefixedJson(outText, mapper);
                JsonNode meta = sc.path("metadata");
                if (parsedOut != null && parsedOut.isObject()) {
                    ObjectNode merged = ((ObjectNode) parsedOut).deepCopy();
                    if (meta.isObject()) {
                        meta.fields().forEachRemaining(entry -> {
                            if (!merged.has(entry.getKey())) {
                                merged.set(entry.getKey(), entry.getValue());
                            }
                        });
                    }
                    return merged;
                }
                if (parsedOut != null) {
                    return parsedOut;
                }
                if (meta.isObject() && !meta.isEmpty()) {
                    return meta;
                }
                return sc;
            }
            return sc;
        }
        return parseJsonOrTitlePrefixedJson(rawText, mapper);
    }

    private static boolean isKompileToolResultEnvelope(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        JsonNode title = node.get("title");
        JsonNode output = node.get("output");
        JsonNode metadata = node.get("metadata");
        int expectedSize = title == null ? 2 : 3;
        return node.size() == expectedSize
                && (title == null || title.isTextual())
                && output != null && output.isTextual()
                && metadata != null && metadata.isObject();
    }

    public static JsonNode parseJsonOrTitlePrefixedJson(String text, ObjectMapper mapper) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        JsonNode direct = tryReadJson(trimmed, mapper);
        if (direct != null) {
            return direct;
        }
        int nl = trimmed.indexOf('\n');
        if (nl >= 0 && nl + 1 < trimmed.length()) {
            String afterTitle = trimmed.substring(nl + 1).trim();
            return tryReadJson(afterTitle, mapper);
        }
        return null;
    }

    private static JsonNode tryReadJson(String candidate, ObjectMapper mapper) {
        if (candidate == null || candidate.length() < 2) {
            return null;
        }
        boolean looksObj = candidate.startsWith("{") && candidate.endsWith("}");
        boolean looksArr = candidate.startsWith("[") && candidate.endsWith("]");
        if (!looksObj && !looksArr) {
            return null;
        }
        try {
            return mapper.readTree(candidate);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static Path resolveKompileBinary() {
        String configured = System.getProperty("kompile.cli.binary");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("KOMPILE_CLI_BINARY");
        }
        if (configured != null && !configured.isBlank()) {
            Path p = Path.of(configured.trim()).toAbsolutePath().normalize();
            if (Files.isExecutable(p)) {
                return p;
            }
        }
        String userHome = System.getProperty("user.home", "");
        if (!userHome.isBlank()) {
            Path homeBin = Path.of(userHome, ".kompile", "bin", "kompile").toAbsolutePath().normalize();
            if (Files.isExecutable(homeBin)) {
                return homeBin;
            }
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null && !pathEnv.isBlank()) {
            for (String dir : pathEnv.split(File.pathSeparator)) {
                if (dir == null || dir.isBlank()) {
                    continue;
                }
                Path candidate = Path.of(dir, "kompile").toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static final class StdioMcpSession {
        private final Path binary;
        private final Path workDir;
        private final String clientName;
        private final ObjectMapper mapper;
        private final AtomicInteger nextId = new AtomicInteger(1);
        private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
        private final Object writeLock = new Object();

        private Process process;
        private BufferedWriter writer;
        private volatile boolean closed;
        @SuppressWarnings("unused")
        private volatile Instant lastUsedAt = Instant.now();

        StdioMcpSession(Path binary, Path workDir, String clientName, ObjectMapper mapper) {
            this.binary = binary;
            this.workDir = workDir;
            this.clientName = clientName;
            this.mapper = mapper;
        }

        void startAndInitialize() throws IOException {
            List<String> cmd = new ArrayList<>();
            cmd.add(binary.toString());
            cmd.add("mcp-stdio");
            cmd.add("--work-dir");
            cmd.add(workDir.toString());
            cmd.add("--profile");
            cmd.add("full");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(workDir.toFile());
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);

            log.info("Starting Kompile MCP harness for workspace {}: {}", workDir, String.join(" ", cmd));
            this.process = pb.start();
            this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));

            Thread readerThread = new Thread(() -> readLoop(reader), "mcp-harness-reader-" + workDir.getFileName());
            readerThread.setDaemon(true);
            readerThread.start();

            ObjectNode initParams = mapper.createObjectNode();
            initParams.put("protocolVersion", "2024-11-05");
            initParams.putObject("capabilities");
            ObjectNode clientInfo = initParams.putObject("clientInfo");
            clientInfo.put("name", clientName);
            clientInfo.put("version", "0.1.0");

            JsonNode initResp = sendRequest("initialize", initParams, Duration.ofSeconds(30));
            if (initResp.has("error") && !initResp.get("error").isNull()) {
                closeQuietly();
                throw new IOException("MCP initialize failed: " + initResp.get("error").toString());
            }
            sendNotification("notifications/initialized", mapper.createObjectNode());
            this.lastUsedAt = Instant.now();
        }

        boolean isAlive() {
            return !closed && process != null && process.isAlive();
        }

        McpToolResponse callTool(String toolName, Map<String, Object> arguments, Duration timeout) throws IOException {
            if (!isAlive()) {
                throw new IOException("MCP harness process is not running for " + workDir);
            }
            this.lastUsedAt = Instant.now();
            ObjectNode params = mapper.createObjectNode();
            params.put("name", toolName);
            params.set("arguments", mapper.valueToTree(arguments != null ? arguments : Map.of()));

            JsonNode response = sendRequest("tools/call", params, timeout);
            if (response.has("error") && !response.get("error").isNull()) {
                JsonNode err = response.get("error");
                String msg = err.path("message").asText(err.toString());
                return McpToolResponse.failure(msg, err.toString());
            }

            JsonNode result = response.path("result");
            boolean isError = result.path("isError").asBoolean(false);
            StringBuilder textBuilder = new StringBuilder();
            JsonNode content = result.path("content");
            if (content.isArray()) {
                for (JsonNode item : content) {
                    if (item.has("text")) {
                        if (textBuilder.length() > 0) {
                            textBuilder.append('\n');
                        }
                        textBuilder.append(item.path("text").asText(""));
                    }
                }
            }
            String rawText = textBuilder.toString();
            JsonNode parsed = extractPayload(result, rawText, mapper);

            if (isError) {
                String errMsg = parsed != null && parsed.has("error")
                        ? parsed.path("error").asText(rawText)
                        : (!rawText.isBlank() ? rawText : "MCP tool " + toolName + " returned an error");
                return McpToolResponse.failure(errMsg, rawText);
            }
            return McpToolResponse.success(parsed, rawText);
        }

        private JsonNode sendRequest(String method, ObjectNode params, Duration timeout) throws IOException {
            int id = nextId.getAndIncrement();
            ObjectNode req = mapper.createObjectNode();
            req.put("jsonrpc", "2.0");
            req.put("id", id);
            req.put("method", method);
            req.set("params", params);

            CompletableFuture<JsonNode> future = new CompletableFuture<>();
            pending.put(id, future);
            try {
                writeLine(mapper.writeValueAsString(req));
                return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for MCP " + method, e);
            } catch (TimeoutException e) {
                throw new IOException("Timed out after " + timeout.toSeconds() + "s waiting for MCP " + method, e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof IOException io) {
                    throw io;
                }
                throw new IOException("MCP " + method + " failed: "
                        + (cause != null ? cause.getMessage() : e.getMessage()), cause);
            } finally {
                pending.remove(id);
            }
        }

        private void sendNotification(String method, ObjectNode params) throws IOException {
            ObjectNode note = mapper.createObjectNode();
            note.put("jsonrpc", "2.0");
            note.put("method", method);
            note.set("params", params);
            writeLine(mapper.writeValueAsString(note));
        }

        private void writeLine(String jsonLine) throws IOException {
            synchronized (writeLock) {
                if (closed || writer == null) {
                    throw new IOException("MCP stdio stream is closed");
                }
                writer.write(jsonLine);
                writer.newLine();
                writer.flush();
            }
        }

        private void readLoop(BufferedReader reader) {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("{")) {
                        continue;
                    }
                    try {
                        JsonNode node = mapper.readTree(trimmed);
                        if (node.has("id") && node.get("id").isInt()) {
                            int id = node.get("id").asInt();
                            CompletableFuture<JsonNode> future = pending.remove(id);
                            if (future != null) {
                                future.complete(node);
                            }
                        }
                    } catch (Exception parseEx) {
                        log.debug("Ignoring non-JSON-RPC line from MCP harness: {}", trimmed);
                    }
                }
            } catch (IOException e) {
                if (!closed) {
                    log.debug("MCP harness reader exited for {}: {}", workDir, e.getMessage());
                }
            } finally {
                IOException eof = new IOException("MCP harness stdout closed for " + workDir);
                for (CompletableFuture<JsonNode> f : pending.values()) {
                    f.completeExceptionally(eof);
                }
                pending.clear();
            }
        }

        void closeQuietly() {
            closed = true;
            try {
                if (writer != null) {
                    writer.close();
                }
            } catch (Exception ignored) {
            }
            if (process != null) {
                process.destroy();
                try {
                    if (!process.waitFor(3, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
        }
    }
}
