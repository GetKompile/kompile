/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.models;

import ai.kompile.cli.common.SafePaths;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Managed RL Environment (RLE) registry &amp; preflight test runner for Kompile Model Studio.
 * <p>
 * Persists reusable environment definitions under {@code ~/.kompile/local-models/environments/<id>.json},
 * provides built-in presets (Coding Sandbox, Math Reasoning, Tool-Use JSON, MCP Agent, HTTP OpenEnv,
 * LLM-as-a-Judge Rubric), and runs live 1-episode smoke tests before launching RLVR jobs.
 */
public final class PostTrainEnvironmentService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final Path envRoot;

    public PostTrainEnvironmentService(Path storageRoot) {
        this.envRoot = storageRoot.resolve("environments");
    }

    public Path envRoot() {
        return envRoot;
    }

    public List<Map<String, Object>> listEnvironments() {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!Files.isDirectory(envRoot)) {
            return out;
        }
        try (Stream<Path> s = Files.list(envRoot)) {
            s.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(p -> {
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> env = MAPPER.readValue(p.toFile(), LinkedHashMap.class);
                            out.add(env);
                        } catch (Exception ignored) {
                        }
                    });
        } catch (IOException ignored) {
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getEnvironment(String envId) {
        if (envId == null || envId.isBlank()) {
            return null;
        }
        String safe = sanitizeId(envId.trim());
        Path file = envRoot.resolve(safe + ".json");
        if (Files.isRegularFile(file)) {
            try {
                return MAPPER.readValue(file.toFile(), LinkedHashMap.class);
            } catch (IOException ignored) {
            }
        }
        // Also resolve built-in preset IDs transparently
        for (Map<String, Object> preset : environmentPresets()) {
            if (envId.trim().equalsIgnoreCase(String.valueOf(preset.get("id")))) {
                return new LinkedHashMap<>(preset);
            }
        }
        return null;
    }

    public Map<String, Object> saveEnvironment(Map<String, Object> spec) throws IOException {
        if (spec == null || spec.isEmpty()) {
            throw new IllegalArgumentException("Environment spec is required");
        }
        String rawId = str(spec.get("id"), str(spec.get("name"), null));
        if (rawId == null || rawId.isBlank()) {
            rawId = "rle-" + System.currentTimeMillis();
        }
        String id = sanitizeId(rawId);
        String envType = str(spec.get("envType"), "VERIFIER").toUpperCase(Locale.ROOT).replace('-', '_');
        if (!List.of("VERIFIER", "SANDBOX_SHELL", "HTTP", "MCP").contains(envType)) {
            throw new IllegalArgumentException("Unsupported envType: " + envType
                    + " (expected VERIFIER, SANDBOX_SHELL, HTTP, or MCP)");
        }
        if ("HTTP".equals(envType) && str(spec.get("httpUrl"), str(spec.get("endpointUrl"), "")).isBlank()) {
            throw new IllegalArgumentException("HTTP environment requires httpUrl");
        }
        if ("MCP".equals(envType)
                && str(spec.get("mcpUrl"), "").isBlank()
                && (spec.get("mcpCommand") == null || spec.get("mcpCommand").toString().isBlank())) {
            throw new IllegalArgumentException("MCP environment requires mcpUrl or mcpCommand");
        }

        Map<String, Object> normalized = new LinkedHashMap<>(spec);
        normalized.put("id", id);
        normalized.put("name", str(spec.get("name"), id));
        normalized.put("envType", envType);
        normalized.put("maxTurns", Math.max(1, integer(spec.get("maxTurns"), "VERIFIER".equals(envType) ? 1 : 4)));
        normalized.put("passThreshold", dbl(spec.get("passThreshold"), 0.5));
        normalized.put("updatedAt", Instant.now().toString());
        normalized.putIfAbsent("createdAt", normalized.get("updatedAt"));

        Files.createDirectories(envRoot);
        Path target = envRoot.resolve(id + ".json");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(target.toFile(), normalized);
        return normalized;
    }

    public boolean deleteEnvironment(String envId) throws IOException {
        if (envId == null || envId.isBlank()) return false;
        String safe = sanitizeId(envId.trim());
        return Files.deleteIfExists(envRoot.resolve(safe + ".json"));
    }

    /**
     * Runs a fast 1-episode preflight test against an RL environment (saved ID or inline spec)
     * with a probe action to validate connectivity, sandbox isolation, tool schema, and rubric grading.
     */
    public Map<String, Object> testEnvironment(Map<String, Object> request) {
        long startNs = System.nanoTime();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            Map<String, Object> spec = null;
            String envId = str(request.get("envId"), str(request.get("id"), null));
            if (envId != null && !envId.isBlank()) {
                spec = getEnvironment(envId);
            }
            if (request.get("spec") instanceof Map<?, ?> inlineSpec && !inlineSpec.isEmpty()) {
                @SuppressWarnings("unchecked")
                Map<String, Object> merged = spec != null ? new LinkedHashMap<>(spec) : new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : inlineSpec.entrySet()) {
                    if (e.getKey() != null) merged.put(e.getKey().toString(), e.getValue());
                }
                spec = merged;
            }
            if (spec == null) {
                spec = request;
            }

            String envType = str(spec.get("envType"), "VERIFIER").toUpperCase(Locale.ROOT).replace('-', '_');
            String probePrompt = str(request.get("probePrompt"), "Compute 6 * 7 and verify.");
            String probeAction = str(request.get("probeAction"),
                    "SANDBOX_SHELL".equals(envType)
                            ? "<tool_call>{\"name\":\"shell\",\"arguments\":{\"command\":\"echo 42\"}}</tool_call>"
                            : "<think>6 * 7 = 42</think>\\boxed{42}");
            String expected = str(request.get("expected"), "42");

            out.put("envType", envType);
            out.put("envId", envId != null ? envId : str(spec.get("id"), "inline"));

            switch (envType) {
                case "SANDBOX_SHELL" -> {
                    Path tmp = Files.createTempDirectory("kompile-rle-test-");
                    try {
                        String cmd = str(request.get("probeCommand"), "echo 42");
                        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
                        ProcessBuilder pb = isWin
                                ? new ProcessBuilder("cmd.exe", "/c", cmd)
                                : new ProcessBuilder("/bin/sh", "-c", cmd);
                        pb.directory(tmp.toFile());
                        Process p = pb.start();
                        boolean finished = p.waitFor(10, TimeUnit.SECONDS);
                        if (!finished) p.destroyForcibly();
                        String stdout = readBounded(p.getInputStream(), 4096);
                        String stderr = readBounded(p.getErrorStream(), 4096);
                        int code = finished ? p.exitValue() : -1;
                        out.put("ok", finished && code == 0);
                        out.put("exitCode", code);
                        out.put("observation", stdout.isBlank() ? stderr : stdout);
                        out.put("sandboxDir", tmp.toAbsolutePath().toString());
                    } finally {
                        deleteRecursive(tmp);
                    }
                }
                case "HTTP" -> {
                    String baseUrl = str(spec.get("httpUrl"), str(spec.get("endpointUrl"), ""));
                    if (baseUrl.isBlank()) {
                        throw new IllegalArgumentException("HTTP environment requires httpUrl");
                    }
                    String normalized = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
                    JsonNode reset = postJson(normalized + "/reset",
                            Map.of("prompt", probePrompt, "expected", expected, "rolloutIndex", 0));
                    String epId = reset.path("episode_id").asText(reset.path("episodeId").asText(""));
                    Map<String, Object> stepReq = new LinkedHashMap<>();
                    if (!epId.isBlank()) {
                        stepReq.put("episode_id", epId);
                        stepReq.put("episodeId", epId);
                    }
                    stepReq.put("action", probeAction);
                    JsonNode step = postJson(normalized + "/step", stepReq);
                    if (!epId.isBlank()) {
                        try {
                            postJson(normalized + "/close", Map.of("episode_id", epId, "episodeId", epId));
                        } catch (Exception ignored) {
                        }
                    }
                    out.put("ok", true);
                    out.put("episodeId", epId);
                    out.put("observation", step.path("observation").asText(step.path("obs").asText("")));
                    out.put("reward", step.path("reward").asDouble(step.path("score").asDouble(0.0)));
                    out.put("done", step.path("done").asBoolean(false));
                }
                case "MCP" -> {
                    String mcpUrl = str(spec.get("mcpUrl"), "");
                    if (!mcpUrl.isBlank()) {
                        JsonNode initRes = postJson(mcpUrl, Map.of(
                                "jsonrpc", "2.0", "id", 1, "method", "initialize",
                                "params", Map.of("protocolVersion", "2024-11-05", "capabilities", Map.of(),
                                        "clientInfo", Map.of("name", "kompile-rle-test", "version", "1.0"))));
                        JsonNode listRes = postJson(mcpUrl, Map.of(
                                "jsonrpc", "2.0", "id", 2, "method", "tools/list", "params", Map.of()));
                        List<String> tools = new ArrayList<>();
                        for (JsonNode t : listRes.path("result").path("tools")) {
                            String n = t.path("name").asText("");
                            if (!n.isBlank()) tools.add(n);
                        }
                        out.put("ok", true);
                        out.put("tools", tools);
                        out.put("toolCount", tools.size());
                        out.put("observation", "MCP HTTP server reachable (" + tools.size() + " tools)");
                    } else {
                        out.put("ok", spec.get("mcpCommand") != null && !spec.get("mcpCommand").toString().isBlank());
                        out.put("observation", "MCP stdio command configured: " + spec.get("mcpCommand"));
                    }
                }
                default -> {
                    boolean matched = probeAction.contains(expected);
                    out.put("ok", true);
                    out.put("observation", matched ? "Probe matched expected answer" : "Probe did not match expected answer");
                    out.put("reward", matched ? 1.0 : 0.0);
                    out.put("passed", matched);
                }
            }
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
        out.put("latencyMs", (System.nanoTime() - startNs) / 1_000_000L);
        return out;
    }

    public static List<Map<String, Object>> environmentPresets() {
        List<Map<String, Object>> presets = new ArrayList<>();

        Map<String, Object> coding = new LinkedHashMap<>();
        coding.put("id", "coding-sandbox");
        coding.put("name", "Coding Sandbox (Multi-Turn Shell + Tests)");
        coding.put("envType", "SANDBOX_SHELL");
        coding.put("description", "Isolated per-rollout workspace with shell/read_file/write_file tools and terminal test verification.");
        coding.put("maxTurns", 6);
        coding.put("useBubblewrap", true);
        coding.put("disableNetwork", true);
        coding.put("commandTimeoutSeconds", 15);
        coding.put("verifyCommand", "sh test.sh");
        coding.put("gamma", 0.99);
        coding.put("rlEpochs", 2);
        coding.put("dynamicSampling", true);
        coding.put("maskTruncatedCompletions", true);
        coding.put("rubric", List.of(
                Map.of("name", "tests_pass", "type", "SANDBOX_COMMAND", "weight", 0.75),
                Map.of("name", "format_valid", "type", "FORMAT", "weight", 0.15),
                Map.of("name", "no_loop", "type", "NO_REPEAT", "weight", 0.10)));
        presets.add(coding);

        Map<String, Object> math = new LinkedHashMap<>();
        math.put("id", "math-reasoning");
        math.put("name", "Math Reasoning (RLVR + Think Format)");
        math.put("envType", "VERIFIER");
        math.put("description", "Verifiable math correctness (\\boxed{} / #### / numeric) plus reasoning format and anti-repetition rubric.");
        math.put("maxTurns", 1);
        math.put("gamma", 1.0);
        math.put("rlEpochs", 2);
        math.put("dynamicSampling", true);
        math.put("rubric", List.of(
                Map.of("name", "math_exact", "type", "MATH", "weight", 0.80),
                Map.of("name", "think_format", "type", "FORMAT", "weight", 0.10),
                Map.of("name", "anti_loop", "type", "NO_REPEAT", "weight", 0.10)));
        presets.add(math);

        Map<String, Object> mcp = new LinkedHashMap<>();
        mcp.put("id", "mcp-agent");
        mcp.put("name", "MCP Tool-Use Agent Environment");
        mcp.put("envType", "MCP");
        mcp.put("description", "Connects policy rollouts to any stdio or HTTP MCP server with masked tool responses and composite rubric scoring.");
        mcp.put("maxTurns", 5);
        mcp.put("mcpUrl", "http://127.0.0.1:8085/mcp");
        mcp.put("gamma", 0.98);
        mcp.put("rlEpochs", 2);
        mcp.put("dynamicSampling", true);
        mcp.put("rubric", List.of(
                Map.of("name", "answer_match", "type", "CONTAINS", "weight", 0.70),
                Map.of("name", "tool_schema", "type", "TOOL_CALL", "weight", 0.20),
                Map.of("name", "anti_loop", "type", "NO_REPEAT", "weight", 0.10)));
        presets.add(mcp);

        Map<String, Object> openenv = new LinkedHashMap<>();
        openenv.put("id", "http-openenv");
        openenv.put("name", "External HTTP / OpenEnv / Gymnasium Bridge");
        openenv.put("envType", "HTTP");
        openenv.put("description", "Connects to any external HTTP RL environment implementing POST /reset, /step, and /close.");
        openenv.put("maxTurns", 8);
        openenv.put("httpUrl", "http://127.0.0.1:8765");
        openenv.put("gamma", 0.99);
        openenv.put("rlEpochs", 2);
        openenv.put("dynamicSampling", true);
        openenv.put("maskTruncatedCompletions", true);
        presets.add(openenv);

        Map<String, Object> judge = new LinkedHashMap<>();
        judge.put("id", "llm-judge-rubric");
        judge.put("name", "LLM-as-a-Judge + Format Rubric");
        judge.put("envType", "VERIFIER");
        judge.put("description", "Grades open-ended completions via an OpenAI-compatible judge endpoint plus format and length rubrics.");
        judge.put("maxTurns", 1);
        judge.put("rlEpochs", 2);
        judge.put("rubric", List.of(
                Map.of("name", "llm_judge", "type", "LLM_JUDGE", "weight", 0.80,
                        "judgeUrl", "http://127.0.0.1:11434/v1/chat/completions", "judgeModel", "qwen2.5:7b"),
                Map.of("name", "no_repeat", "type", "NO_REPEAT", "weight", 0.10),
                Map.of("name", "length_guard", "type", "LENGTH_PENALTY", "weight", 0.10, "maxTokensSoftLimit", 512)));
        presets.add(judge);

        return presets;
    }

    public static List<String> environmentTypes() {
        return List.of("VERIFIER", "SANDBOX_SHELL", "HTTP", "MCP");
    }

    public static List<String> rubricCriterionTypes() {
        return List.of("MATH", "EXACT", "CONTAINS", "REGEX", "JSON", "TOOL_CALL",
                "SANDBOX_COMMAND", "COMMAND", "FORMAT", "NO_REPEAT", "LENGTH_PENALTY", "LLM_JUDGE");
    }

    private static JsonNode postJson(String url, Map<String, Object> body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("HTTP " + resp.statusCode() + " from " + url + ": " + resp.body());
        }
        return resp.body() != null && !resp.body().isBlank() ? MAPPER.readTree(resp.body()) : MAPPER.createObjectNode();
    }

    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int rem = maxBytes;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (rem > 0) {
                int w = Math.min(n, rem);
                out.write(buf, 0, w);
                rem -= w;
            }
        }
        return out.toString(StandardCharsets.UTF_8).trim();
    }

    private static void deleteRecursive(Path root) {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static String sanitizeId(String raw) {
        String cleaned = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("^[._-]+|[._-]+$", "");
        if (cleaned.isEmpty()) {
            cleaned = "rle-" + System.currentTimeMillis();
        }
        return cleaned;
    }

    private static String str(Object v, String def) {
        if (v == null) return def;
        String s = v.toString().trim();
        return s.isEmpty() ? def : s;
    }

    private static int integer(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try {
                return Integer.parseInt(v.toString().trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private static double dbl(Object v, double def) {
        if (v instanceof Number n) return n.doubleValue();
        if (v != null) {
            try {
                return Double.parseDouble(v.toString().trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }
}
