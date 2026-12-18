/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java stdio JSON-RPC 2.0 client for Kompile's embedded project-local backend
 * ({@code kompile mcp-stdio --work-dir <dir> --no-daemon}).
 *
 * <p>Requires ZERO Kompile HTTP server, ZERO ports, and ZERO Spring web app — invokes
 * {@code LocalProjectCrawlBackend}, {@code LocalProjectGraphBackend},
 * {@code LocalGraphReasoningBridge} (ADMM PSL, MEBN, OWL-RL, TransE KGE, QBAF adjudication),
 * and {@code LocalProjectRagSearch} directly against {@code <projectDir>}.</p>
 */
public final class KompileLocalMcpClient implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern CACHED_REF_RE = Pattern.compile("\\[Full result cached as ref:([^\\s\\]]+)");
    private static final Pattern PAGE_BOUNDED_RE = Pattern.compile(
            "\\n?\\.\\.\\. \\(page bounded; continue with offset=(\\d+), character_offset=(\\d+)\\)\\s*$");
    private static final int MAX_DEREF_PAGES = 20;
    private static final int MAX_DEREF_CHARS = 128_000;

    private final String kompileBin;
    private final Path projectDir;
    private final AtomicLong nextId = new AtomicLong(1);
    private Process process;
    private BufferedWriter writer;
    private BufferedReader reader;
    private CompletableFuture<String> stderrDrain;

    public KompileLocalMcpClient(String kompileBin, Path projectDir) {
        this.kompileBin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;
        this.projectDir = projectDir.toAbsolutePath().normalize();
    }

    public Path projectDir() {
        return projectDir;
    }

    public synchronized void start() throws IOException {
        if (process != null && process.isAlive()) {
            return;
        }
        Files.createDirectories(projectDir);
        ensureIsolatedProjectBoundary(projectDir);
        List<String> cmd = List.of(
                kompileBin,
                "mcp-stdio",
                "--work-dir", projectDir.toString(),
                "--no-daemon");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(projectDir.toFile());
        pb.redirectErrorStream(false);
        this.process = pb.start();
        this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        this.stderrDrain = CompletableFuture.supplyAsync(() -> {
            try {
                return new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        });

        ObjectNode initParams = MAPPER.createObjectNode();
        initParams.put("protocolVersion", "2024-11-05");
        initParams.putObject("capabilities");
        ObjectNode info = initParams.putObject("clientInfo");
        info.put("name", "kompile-eval-local");
        info.put("version", "1.0.0");
        sendRequest("initialize", initParams);
        sendNotification("notifications/initialized", MAPPER.createObjectNode());
    }

    /**
     * If {@code dir} has no {@code kompile.project.json} of its own but lives underneath an
     * ancestor directory that does, write a minimal standalone {@code kompile.project.json} so
     * {@code KompileProjectStore.findProjectRoot} stops at {@code dir} instead of silently
     * crawling into an unrelated parent repository's knowledge base.
     */
    static void ensureIsolatedProjectBoundary(Path dir) throws IOException {
        Path manifest = dir.resolve("kompile.project.json");
        if (Files.exists(manifest)) {
            return;
        }
        boolean hasAncestorManifest = false;
        Path cursor = dir.getParent();
        while (cursor != null) {
            if (Files.isRegularFile(cursor.resolve("kompile.project.json"))) {
                hasAncestorManifest = true;
                break;
            }
            cursor = cursor.getParent();
        }
        if (!hasAncestorManifest) {
            return;
        }
        String name = dir.getFileName() == null ? "eval-project" : dir.getFileName().toString();
        ObjectNode root = MAPPER.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("projectId", UUID.nameUUIDFromBytes(dir.toString().getBytes(StandardCharsets.UTF_8)).toString());
        root.put("name", name);
        root.put("lifecycle", "ACTIVE");
        Files.writeString(manifest, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n",
                StandardCharsets.UTF_8);
    }

    public record ToolCallOutcome(boolean isError, String text, JsonNode parsedJson) {
    }

    /** Invoke any embedded local MCP tool (e.g. {@code crawl_source}, {@code ask_graph_verify}, {@code rag_search}). */
    public synchronized ToolCallOutcome callTool(String toolName, Map<String, Object> arguments) throws IOException {
        start();
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", MAPPER.valueToTree(arguments == null ? Map.of() : arguments));
        JsonNode result = sendRequest("tools/call", params);
        boolean isError = result.path("isError").asBoolean(false);
        StringBuilder text = new StringBuilder();
        JsonNode content = result.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                if ("text".equals(item.path("type").asText())) {
                    if (!text.isEmpty()) text.append('\n');
                    text.append(item.path("text").asText(""));
                }
            }
        }
        String raw = text.toString();
        if (!isError && !"fetch_result".equals(toolName)) {
            Matcher refMatcher = CACHED_REF_RE.matcher(raw);
            if (refMatcher.find()) {
                String handle = refMatcher.group(1);
                String dereferenced = dereferenceCachedResult(handle);
                if (dereferenced != null && !dereferenced.isBlank()) {
                    raw = dereferenced;
                }
            }
        }
        JsonNode parsed = tryParseJson(raw);
        return new ToolCallOutcome(isError, raw, parsed);
    }

    /**
     * Automatically dereference Kompile MCP's {@code [Full result cached as ref:ID]} handles via
     * {@code fetch_result} so downstream RAG/evaluation consumers receive full retrieved chunks
     * instead of a 10-line preview stub.
     */
    private String dereferenceCachedResult(String handle) throws IOException {
        StringBuilder full = new StringBuilder();
        int offset = 1;
        int charOffset = 0;
        for (int page = 0; page < MAX_DEREF_PAGES && full.length() < MAX_DEREF_CHARS; page++) {
            Map<String, Object> fetchArgs = new LinkedHashMap<>();
            fetchArgs.put("result_id", handle);
            fetchArgs.put("offset", offset);
            fetchArgs.put("limit", 200);
            if (charOffset > 0) {
                fetchArgs.put("character_offset", charOffset);
            }
            ToolCallOutcome pageOut = callTool("fetch_result", fetchArgs);
            if (pageOut.isError() || pageOut.text() == null || pageOut.text().isEmpty()) {
                break;
            }
            String chunk = pageOut.text();
            String headerPrefix = "fetch_result: " + handle + "\n";
            if (chunk.startsWith(headerPrefix)) {
                chunk = chunk.substring(headerPrefix.length());
            }
            Matcher cont = PAGE_BOUNDED_RE.matcher(chunk);
            boolean hasMore = false;
            if (cont.find()) {
                int nextOffset = Integer.parseInt(cont.group(1));
                int nextChar = Integer.parseInt(cont.group(2));
                chunk = chunk.substring(0, cont.start());
                if (nextOffset > offset || (nextOffset == offset && nextChar > charOffset)) {
                    offset = nextOffset;
                    charOffset = nextChar;
                    hasMore = true;
                }
            }
            full.append(chunk);
            if (!hasMore) {
                break;
            }
        }
        return full.toString();
    }

    /**
     * Crawl a local file through the real embedded {@code LocalProjectCrawlBackend} into
     * {@code <projectDir>/data/crawls/.../graph.kgraph}, blocking until completion.
     */
    public ToolCallOutcome crawlFile(Path sourceFile, List<String> steps, String provider, String model) throws IOException {
        return crawlFile(sourceFile, steps, provider, model, null);
    }

    /**
     * Crawl a local file through the real embedded {@code LocalProjectCrawlBackend} into
     * {@code <projectDir>/data/crawls/.../graph.kgraph}, routing graph extraction explicitly
     * through {@code CHAT_MODEL} when {@code provider} is supplied so native structured-output
     * routes (e.g. Claude Code CLI {@code --json-schema}) are used instead of legacy CLI runners.
     */
    public ToolCallOutcome crawlFile(
            Path sourceFile, List<String> steps, String provider, String model, String thinking) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("path", sourceFile.toAbsolutePath().normalize().toString());
        args.put("async", false);
        if (steps != null && !steps.isEmpty()) {
            args.put("steps", steps);
        }
        boolean wantsGraphExtraction = steps == null || steps.isEmpty()
                || steps.stream().anyMatch(s -> "GRAPH_EXTRACTION".equalsIgnoreCase(s));
        if (wantsGraphExtraction && provider != null && !provider.isBlank()) {
            Map<String, Object> backend = new LinkedHashMap<>();
            backend.put("id", "native-chat-eval");
            backend.put("type", "CHAT_MODEL");
            backend.put("provider", provider.trim());
            if (model != null && !model.isBlank()) {
                backend.put("modelName", model.trim());
            }
            if (thinking != null && !thinking.isBlank()) {
                backend.put("thinking", thinking.trim());
            }
            backend.put("priority", 1);
            backend.put("enabled", true);
            Map<String, Object> route = new LinkedHashMap<>();
            route.put("fallbackEnabled", false);
            route.put("backends", List.of(backend));
            args.put("processingRoute", route);
        }
        return callTool("crawl_source", args);
    }

    /** Run embedded {@code ask_graph_verify} against the project-local {@code .kgraph}. */
    public ToolCallOutcome verifyClaim(String atom, double minConfidence) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("atom", atom);
        args.put("minConfidence", minConfidence);
        return callTool("ask_graph_verify", args);
    }

    /** Run embedded {@code ask_graph_query} against the project-local {@code .kgraph}. */
    public ToolCallOutcome queryGraph(List<GraphBenchmarkRunner.ConjunctSpec> conjuncts, int maxResults) throws IOException {
        List<Map<String, Object>> list = new ArrayList<>();
        for (GraphBenchmarkRunner.ConjunctSpec c : conjuncts) {
            list.add(Map.of("predicate", c.predicate(), "args", c.args()));
        }
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("conjuncts", list);
        args.put("maxResults", maxResults);
        return callTool("ask_graph_query", args);
    }

    /** Run embedded {@code rag_search} (SameDiff hybrid semantic/lexical search over local crawl dir). */
    public ToolCallOutcome ragSearch(String query, int limit) throws IOException {
        return callTool("rag_search", Map.of("query", query, "limit", limit));
    }

    /** Run embedded {@code knowledge_search} (chunks + graph evidence from local .kgraph). */
    public ToolCallOutcome knowledgeSearch(String query, int limit) throws IOException {
        return callTool("knowledge_search", Map.of("query", query, "limit", limit));
    }

    /** Run embedded {@code graph_search} (entities & relations in local .kgraph). */
    public ToolCallOutcome graphSearch(String query, int limit) throws IOException {
        return graphSearch(query, "LOCAL", limit);
    }

    /**
     * Run embedded {@code graph_search} with explicit {@code search_type} ({@code LOCAL},
     * {@code HYBRID} for 1-hop expansion + Personalized PageRank, or {@code GLOBAL} for 2-hop
     * expansion + PPR + Louvain communities).
     */
    public ToolCallOutcome graphSearch(String query, String searchType, int maxResults) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("query", query);
        if (searchType != null && !searchType.isBlank()) {
            args.put("search_type", searchType);
        }
        args.put("max_results", Math.max(1, maxResults));
        return callTool("graph_search", args);
    }

    /** Run embedded {@code graph_reason} (verdict, evidence & reasoning trace). */
    public ToolCallOutcome graphReason(String target) throws IOException {
        return callTool("graph_reason", Map.of("target", target));
    }

    /** Run embedded {@code knowledge_graph} utility action (e.g. {@code statistics}, {@code list_predicates}). */
    public ToolCallOutcome knowledgeGraph(String action) throws IOException {
        return callTool("knowledge_graph", Map.of("action", action));
    }

    private JsonNode sendRequest(String method, ObjectNode params) throws IOException {
        long id = nextId.getAndIncrement();
        ObjectNode req = MAPPER.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", method);
        req.set("params", params);
        writer.write(MAPPER.writeValueAsString(req));
        writer.write('\n');
        writer.flush();

        while (true) {
            String line = reader.readLine();
            if (line == null) {
                String errTail = stderrTail();
                throw new IOException("kompile mcp-stdio closed unexpectedly while waiting for " + method
                        + (errTail.isBlank() ? "" : " (stderr: " + errTail + ")"));
            }
            String trimmed = line.trim();
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue;
            JsonNode msg;
            try {
                msg = MAPPER.readTree(trimmed);
            } catch (Exception ignored) {
                continue;
            }
            if (!msg.has("id") || msg.get("id").isNull()) {
                // Notification — keep reading for our response id.
                continue;
            }
            if (msg.get("id").asLong(-1L) == id) {
                if (msg.has("error") && !msg.get("error").isNull()) {
                    throw new IOException("MCP error on " + method + ": " + msg.get("error").toString());
                }
                return msg.path("result");
            }
        }
    }

    private void sendNotification(String method, ObjectNode params) throws IOException {
        ObjectNode note = MAPPER.createObjectNode();
        note.put("jsonrpc", "2.0");
        note.put("method", method);
        note.set("params", params);
        writer.write(MAPPER.writeValueAsString(note));
        writer.write('\n');
        writer.flush();
    }

    private static JsonNode tryParseJson(String text) {
        if (text == null) return null;
        String trimmed = text.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return MAPPER.readTree(trimmed);
            } catch (Exception ignored) {
            }
        }
        int brace = trimmed.indexOf('{');
        if (brace >= 0) {
            try {
                return MAPPER.readTree(trimmed.substring(brace));
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String stderrTail() {
        if (stderrDrain == null || !stderrDrain.isDone()) return "";
        String s = stderrDrain.getNow("");
        return s.length() <= 400 ? s : s.substring(s.length() - 400);
    }

    @Override
    public synchronized void close() {
        if (writer != null) {
            try { writer.close(); } catch (IOException ignored) {}
            writer = null;
        }
        if (reader != null) {
            try { reader.close(); } catch (IOException ignored) {}
            reader = null;
        }
        if (process != null) {
            process.destroy();
            try {
                if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
            process = null;
        }
    }
}
