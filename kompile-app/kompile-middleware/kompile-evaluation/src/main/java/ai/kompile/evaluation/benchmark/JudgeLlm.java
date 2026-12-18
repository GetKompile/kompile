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

import ai.kompile.cli.common.agent.acp.AcpClientHandlers;
import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Spring-free LLM completion interface for evaluation judges and A/B generation.
 *
 * <p>Supports driving Kompile's own ACP v1 server ({@code kompile acp}) over a persistent
 * {@link AcpClientSession} — reusing whatever subscription, OAuth account ({@code --credential}),
 * or native CLI login Kompile already manages with zero fixed API keys — as well as direct
 * Anthropic Messages API and OpenAI-compatible endpoints (including a local {@code samediff-llm}
 * server).</p>
 */
@FunctionalInterface
public interface JudgeLlm extends AutoCloseable {

    String complete(String prompt) throws IOException;

    @Override
    default void close() {
    }

    /**
     * Black-box completion over a persistent {@code kompile acp} subprocess using Kompile's own
     * managed credentials (subscriptions, OAuth accounts, native CLI logins, or API keys).
     */
    static JudgeLlm kompile(String kompileBin, String provider, String model, String auth, String credential) {
        return kompile(kompileBin, provider, model, auth, credential, null);
    }

    /**
     * Black-box completion over a persistent {@code kompile acp} subprocess with optional reasoning
     * effort ({@code --effort}).
     */
    static JudgeLlm kompile(String kompileBin, String provider, String model, String auth,
                            String credential, String effort) {
        return new KompileAcpClient(kompileBin, provider, model, auth, credential, effort, null, null, null, false);
    }

    /**
     * Black-box completion over a persistent {@code kompile acp} subprocess supporting any Kompile
     * provider (cloud vendors, {@code kompile-local}/{@code local}, {@code ollama}, {@code vllm},
     * {@code lmstudio}, {@code custom} with {@code apiBase}, or native vendor CLIs) and optional
     * {@code --agent} override.
     */
    static JudgeLlm kompile(String kompileBin, String provider, String model, String auth,
                            String credential, String effort, String apiBase, String agentName) {
        return new KompileAcpClient(kompileBin, provider, model, auth, credential, effort, apiBase, agentName, null, false);
    }

    /**
     * Stock Claude Code ({@code claude -p --tools ""}) completion using Claude Code's own
     * subscription login — zero fixed API keys, isolated empty working directory.
     */
    static JudgeLlm claudeCode(String claudeBin, String model, String effort) {
        return new ClaudeCodeClient(claudeBin, model, effort, null);
    }

    /**
     * Tool-enabled Kompile ACP agent harness pointed at {@code workingDirectory} (e.g. a crawled
     * project directory with {@code knowledge_search}, {@code graph_search}, {@code ask_graph_verify},
     * {@code read}, {@code grep}, {@code glob} available autonomously). Opens a fresh isolated
     * session per question while keeping the underlying {@code kompile acp} process warm.
     */
    static JudgeLlm kompileAgent(String kompileBin, String provider, String model,
                                 String auth, String credential, String effort, Path workingDirectory) {
        return new KompileAcpClient(kompileBin, provider, model, auth, credential, effort, null, null, workingDirectory, true);
    }

    /**
     * Tool-enabled Kompile ACP agent harness with optional {@code --base-url} and {@code --agent}
     * overrides for local models, OpenAI-compatible servers, and cross-vendor benchmarking.
     */
    static JudgeLlm kompileAgent(String kompileBin, String provider, String model,
                                 String auth, String credential, String effort,
                                 String apiBase, String agentName, Path workingDirectory) {
        return new KompileAcpClient(kompileBin, provider, model, auth, credential, effort, apiBase, agentName, workingDirectory, true);
    }

    /** Measured telemetry parsed from a headless agent run (nulls = unmeasured, never fabricated). */
    record RunTelemetry(
            String text,
            Long inputTokens,
            Long outputTokens,
            Long cacheReadTokens,
            Long cacheWriteTokens,
            int toolCalls,
            String error) {
    }

    static JudgeLlm anthropic(String apiKey, String model, String apiBase) {
        return new AnthropicClient(apiKey, model, apiBase);
    }

    static JudgeLlm openAiCompatible(String apiKey, String model, String apiBase) {
        return new OpenAiCompatibleClient(apiKey, model, apiBase, 300);
    }

    static JudgeLlm openAiCompatible(String apiKey, String model, String apiBase, int timeoutSeconds) {
        return new OpenAiCompatibleClient(apiKey, model, apiBase, timeoutSeconds);
    }

    /** Default OpenAI-compatible {@code /v1} base URL for local and cloud runner presets. */
    static String defaultOpenAiCompatibleBaseUrl(String runnerOrProvider) {
        if (runnerOrProvider == null || runnerOrProvider.isBlank()) {
            return OpenAiCompatibleClient.DEFAULT_BASE;
        }
        return switch (runnerOrProvider.trim().toLowerCase(Locale.ROOT)) {
            case "ollama" -> "http://localhost:11434/v1";
            case "vllm" -> "http://localhost:8000/v1";
            case "lmstudio" -> "http://localhost:1234/v1";
            case "samediff-llm", "kompile-local", "local" -> "http://localhost:8080/v1";
            case "openai" -> "https://api.openai.com/v1";
            case "openrouter" -> "https://openrouter.ai/api/v1";
            case "groq" -> "https://api.groq.com/openai/v1";
            case "deepseek" -> "https://api.deepseek.com/v1";
            case "xai" -> "https://api.x.ai/v1";
            case "together" -> "https://api.together.xyz/v1";
            case "fireworks" -> "https://api.fireworks.ai/inference/v1";
            default -> OpenAiCompatibleClient.DEFAULT_BASE;
        };
    }

    /**
     * Strip leading {@code <think>...</think>} blocks emitted by small/local reasoning models
     * (e.g., Qwen3, DeepSeek-R1) so strict EM/F1/numeric scorers evaluate only the final answer.
     */
    static String stripThinkTags(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text.replaceAll("(?is)<think>.*?</think>\\s*", "").trim();
        return cleaned.isEmpty() ? text.trim() : cleaned;
    }

    /**
     * Drives a single persistent {@code kompile acp} process via {@link AcpClientSession},
     * opening a fresh isolated ACP session per prompt turn so evaluation items never leak
     * context across queries while avoiding per-prompt JVM startup overhead.
     */
    final class KompileAcpClient implements JudgeLlm {
        private static final String NO_TOOLS_PREFIX =
                "Respond directly from the prompt below without calling tools or inspecting external files.\n\n";

        private final String kompileBin;
        private final String provider;
        private final String model;
        private final String auth;
        private final String credential;
        private final String effort;
        private final String apiBase;
        private final String agentName;
        private final Path explicitWorkingDirectory;
        private final boolean allowTools;
        private Path tempWorkingDirectory;
        private final AcpClientSession session;

        KompileAcpClient(String kompileBin, String provider, String model, String auth,
                         String credential, String effort, Path workingDirectory) {
            this(kompileBin, provider, model, auth, credential, effort, null, null, workingDirectory, false);
        }

        KompileAcpClient(String kompileBin, String provider, String model, String auth,
                         String credential, String effort, Path workingDirectory, boolean allowTools) {
            this(kompileBin, provider, model, auth, credential, effort, null, null, workingDirectory, allowTools);
        }

        KompileAcpClient(String kompileBin, String provider, String model, String auth,
                         String credential, String effort, String apiBase, String agentName,
                         Path workingDirectory, boolean allowTools) {
            this.kompileBin = (kompileBin == null || kompileBin.isBlank()) ? "kompile" : kompileBin;
            this.provider = provider;
            this.model = model;
            this.auth = auth;
            this.credential = credential;
            this.effort = effort;
            this.apiBase = apiBase;
            this.agentName = agentName;
            this.explicitWorkingDirectory = workingDirectory == null
                    ? null
                    : workingDirectory.toAbsolutePath().normalize();
            this.allowTools = allowTools;
            this.session = new AcpClientSession();
        }

        List<String> buildAcpArgs() {
            List<String> args = new ArrayList<>();
            args.add("acp");
            if (agentName != null && !agentName.isBlank()) {
                args.add("--agent");
                args.add(agentName.trim());
            }
            if (provider != null && !provider.isBlank()) {
                String p = provider.trim();
                if ("local".equalsIgnoreCase(p)) {
                    p = "kompile-local";
                }
                args.add("--provider");
                args.add(p);
            }
            if (auth != null && !auth.isBlank()) {
                args.add("--auth");
                args.add(auth.trim());
            }
            if (credential != null && !credential.isBlank()) {
                args.add("--credential");
                args.add(credential.trim());
            }
            if (apiBase != null && !apiBase.isBlank()) {
                args.add("--base-url");
                args.add(apiBase.trim());
            }
            if (model != null && !model.isBlank()) {
                args.add("--model");
                args.add(model.trim());
            }
            if (effort != null && !effort.isBlank()) {
                args.add("--effort");
                args.add(effort.trim());
            }
            if (allowTools) {
                args.add("--dangerously-skip-permissions");
            } else {
                args.add("--no-tools");
            }
            args.add("--no-client-fs");
            args.add("--no-client-terminal");
            return args;
        }

        private Path resolveWorkingDirectory() throws IOException {
            if (explicitWorkingDirectory != null) {
                return explicitWorkingDirectory;
            }
            if (tempWorkingDirectory == null) {
                // Isolate eval completions in an empty temp dir so the agent cannot
                // read repository dataset files (preventing data leakage and tool loops).
                tempWorkingDirectory = Files.createTempDirectory("kompile-eval-acp-");
            }
            return tempWorkingDirectory;
        }

        private AcpClientSession.Launch buildLaunch() throws IOException {
            return new AcpClientSession.Launch(
                    kompileBin,
                    buildAcpArgs(),
                    resolveWorkingDirectory(),
                    Map.of(),
                    List.of(),
                    new AcpProtocol.ClientCapabilities(false, false, false),
                    new AcpProtocol.ImplementationInfo("kompile-eval", "Kompile Eval Runner", "1.0.0"),
                    AcpClientHandlers.policyPermissionHandler(allowTools),
                    null,
                    null,
                    null);
        }

        @Override
        public synchronized String complete(String prompt) throws IOException {
            try {
                session.open(buildLaunch(), null);
                String body = prompt == null ? "" : prompt;
                String fullPrompt = allowTools ? body : (NO_TOOLS_PREFIX + body);
                AtomicInteger toolCalls = new AtomicInteger();
                List<String> toolsUsed = new ArrayList<>();
                AcpClientSession.TurnResult result = session.prompt(
                        fullPrompt,
                        List.of(),
                        allowTools ? ev -> {
                            if (ev instanceof AcpEvent.ToolStarted ts) {
                                toolCalls.incrementAndGet();
                                if (toolsUsed.size() < 16 && ts.name() != null) {
                                    String label = ts.name();
                                    if ("ToolSearch".equals(label) && ts.input() != null && !ts.input().isBlank()) {
                                        String compact = ts.input().replaceAll("\\s+", " ").trim();
                                        if (compact.length() > 48) {
                                            compact = compact.substring(0, 48) + "...";
                                        }
                                        label = label + "(" + compact + ")";
                                    }
                                    toolsUsed.add(label);
                                }
                            }
                        } : null,
                        null,
                        null,
                        0L);
                if (allowTools) {
                    System.err.println("[kompile-agent] toolCalls=" + toolCalls.get() + " tools=" + toolsUsed);
                    System.err.flush();
                }
                return result.text() == null ? "" : result.text().trim();
            } catch (AcpClientSession.NotStartedException e) {
                throw new IOException("Failed to start kompile acp: " + e.getMessage(), e);
            } catch (AcpClientSession.TurnFailedException e) {
                throw new IOException("kompile acp turn failed (" + e.kind() + "): " + e.getMessage(), e);
            } finally {
                try {
                    session.closeSession();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException | TimeoutException ignored) {
                    session.forgetSession();
                }
            }
        }

        @Override
        public synchronized void close() {
            session.close();
            if (tempWorkingDirectory != null) {
                try {
                    Files.deleteIfExists(tempWorkingDirectory);
                } catch (IOException ignored) {
                }
                tempWorkingDirectory = null;
            }
        }
    }

    /**
     * Stock Claude Code ({@code claude -p}) completion client for apples-to-apples head-to-head
     * comparisons against Kompile. Runs tool-free in an isolated empty temp directory.
     */
    final class ClaudeCodeClient implements JudgeLlm {
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private final String claudeBin;
        private final String model;
        private final String effort;
        private final Path explicitWorkingDirectory;
        private Path tempWorkingDirectory;

        ClaudeCodeClient(String claudeBin, String model, String effort, Path workingDirectory) {
            this.claudeBin = (claudeBin == null || claudeBin.isBlank()) ? "claude" : claudeBin;
            this.model = model;
            this.effort = effort;
            this.explicitWorkingDirectory = workingDirectory == null
                    ? null
                    : workingDirectory.toAbsolutePath().normalize();
        }

        List<String> buildCommand() {
            List<String> cmd = new ArrayList<>();
            cmd.add(claudeBin);
            cmd.add("-p");
            cmd.add("--output-format");
            cmd.add("stream-json");
            cmd.add("--verbose");
            cmd.add("--no-session-persistence");
            cmd.add("--strict-mcp-config");
            cmd.add("--setting-sources");
            cmd.add("");
            cmd.add("--tools");
            cmd.add("");
            if (model != null && !model.isBlank()) {
                cmd.add("--model");
                cmd.add(model.trim());
            }
            if (effort != null && !effort.isBlank()) {
                cmd.add("--effort");
                cmd.add(effort.trim());
            }
            return cmd;
        }

        private Path resolveWorkingDirectory() throws IOException {
            if (explicitWorkingDirectory != null) {
                return explicitWorkingDirectory;
            }
            if (tempWorkingDirectory == null) {
                tempWorkingDirectory = Files.createTempDirectory("kompile-eval-claude-");
            }
            return tempWorkingDirectory;
        }

        @Override
        public synchronized String complete(String prompt) throws IOException {
            IOException lastErr = null;
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    return runOnce(prompt, 120);
                } catch (IOException e) {
                    lastErr = e;
                    if (attempt == 1 && e.getMessage() != null && e.getMessage().contains("timed out")) {
                        System.err.println("[claude-code] turn timed out after 120s, retrying once...");
                        continue;
                    }
                    throw e;
                }
            }
            throw lastErr;
        }

        private String runOnce(String prompt, long timeoutSeconds) throws IOException {
            ProcessBuilder pb = new ProcessBuilder(buildCommand());
            pb.directory(resolveWorkingDirectory().toFile());
            pb.environment().remove("CLAUDECODE");
            pb.environment().remove("MAX_THINKING_TOKENS");
            pb.environment().remove("CLAUDE_CODE_EFFORT_LEVEL");
            pb.redirectErrorStream(false);
            Process proc = pb.start();
            try (OutputStream os = proc.getOutputStream()) {
                os.write((prompt == null ? "" : prompt).getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            CompletableFuture<String> stdoutFuture =
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            return new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            return "";
                        }
                    });
            CompletableFuture<String> stderrFuture =
                    CompletableFuture.supplyAsync(() -> {
                        try {
                            return new String(proc.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                        } catch (IOException e) {
                            return "";
                        }
                    });
            boolean finished;
            try {
                finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                proc.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted running claude -p", e);
            }
            if (!finished) {
                proc.destroyForcibly();
                throw new IOException("claude -p timed out after " + timeoutSeconds + "s");
            }
            int code = proc.exitValue();
            String stdout = stdoutFuture.join();
            String stderr = stderrFuture.join();
            RunTelemetry telemetry = parseClaudeStreamJson(stdout);
            if (code != 0) {
                String msg = telemetry.error() != null && !telemetry.error().isBlank()
                        ? telemetry.error()
                        : (stderr.isBlank() ? stdout : stderr);
                throw new IOException("claude -p exited " + code + ": " + truncate(msg));
            }
            if (telemetry.error() != null && !telemetry.error().isBlank()) {
                throw new IOException("claude -p failed: " + truncate(telemetry.error()));
            }
            return telemetry.text() == null ? "" : telemetry.text().trim();
        }

        /**
         * Parse {@code claude -p --output-format stream-json --verbose} NDJSON output into text,
         * measured token usage, tool call count, and error (if any).
         */
        static RunTelemetry parseClaudeStreamJson(String ndjson) {
            String resultText = null;
            StringBuilder assistantText = new StringBuilder();
            Long inputTokens = null;
            Long outputTokens = null;
            Long cacheRead = null;
            Long cacheWrite = null;
            int toolCalls = 0;
            String error = null;

            if (ndjson != null) {
                for (String line : ndjson.split("\n")) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue;
                    try {
                        JsonNode root = MAPPER.readTree(trimmed);
                        String type = root.path("type").asText("");
                        if ("assistant".equals(type)) {
                            JsonNode content = root.path("message").path("content");
                            if (content.isArray()) {
                                for (JsonNode block : content) {
                                    String bt = block.path("type").asText("");
                                    if ("text".equals(bt)) {
                                        assistantText.append(block.path("text").asText(""));
                                    } else if ("tool_use".equals(bt)) {
                                        toolCalls++;
                                    }
                                }
                            }
                        } else if ("result".equals(type)) {
                            if (root.path("is_error").asBoolean(false)) {
                                error = root.path("result").asText("unknown error");
                            } else if (root.has("result") && root.get("result").isTextual()) {
                                resultText = root.get("result").asText();
                            }
                            JsonNode usage = root.path("usage");
                            if (usage.isObject()) {
                                if (usage.has("input_tokens")) inputTokens = usage.path("input_tokens").asLong();
                                if (usage.has("output_tokens")) outputTokens = usage.path("output_tokens").asLong();
                                if (usage.has("cache_read_input_tokens")) cacheRead = usage.path("cache_read_input_tokens").asLong();
                                if (usage.has("cache_creation_input_tokens")) cacheWrite = usage.path("cache_creation_input_tokens").asLong();
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
            String finalText = resultText != null ? resultText : assistantText.toString();
            return new RunTelemetry(finalText, inputTokens, outputTokens, cacheRead, cacheWrite, toolCalls, error);
        }

        @Override
        public synchronized void close() {
            if (tempWorkingDirectory != null) {
                try {
                    Files.deleteIfExists(tempWorkingDirectory);
                } catch (IOException ignored) {
                }
                tempWorkingDirectory = null;
            }
        }
    }

    final class AnthropicClient implements JudgeLlm {
        private static final String DEFAULT_BASE = "https://api.anthropic.com";
        private static final String ANTHROPIC_VERSION = "2023-06-01";
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private final String apiKey;
        private final String model;
        private final String endpoint;
        private final HttpClient http;

        AnthropicClient(String apiKey, String model, String apiBase) {
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalArgumentException("Anthropic API key is required (set ANTHROPIC_API_KEY)");
            }
            this.apiKey = apiKey;
            this.model = (model == null || model.isBlank()) ? "claude-sonnet-4-6" : model;
            String base = (apiBase == null || apiBase.isBlank()) ? DEFAULT_BASE : apiBase.replaceAll("/+$", "");
            this.endpoint = base.endsWith("/v1/messages") ? base : base + "/v1/messages";
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        }

        @Override
        public String complete(String prompt) throws IOException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("max_tokens", 1024);
            body.put("temperature", 0.0);
            body.put("messages", List.of(Map.of("role", "user", "content", prompt)));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(120))
                    .header("Content-Type", "application/json")
                    .header("x-api-key", apiKey)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();

            try {
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("Anthropic API HTTP " + resp.statusCode() + ": " + truncate(resp.body()));
                }
                JsonNode root = MAPPER.readTree(resp.body());
                JsonNode content = root.path("content");
                StringBuilder sb = new StringBuilder();
                if (content.isArray()) {
                    for (JsonNode block : content) {
                        if ("text".equals(block.path("type").asText())) {
                            sb.append(block.path("text").asText());
                        }
                    }
                }
                return sb.toString().trim();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted calling Anthropic API", e);
            }
        }
    }

    final class OpenAiCompatibleClient implements JudgeLlm {
        private static final String DEFAULT_BASE = "http://localhost:8080/v1";
        private static final ObjectMapper MAPPER = new ObjectMapper();

        private final String apiKey;
        private final String model;
        private final String endpoint;
        private final int timeoutSeconds;
        private final HttpClient http;

        OpenAiCompatibleClient(String apiKey, String model, String apiBase) {
            this(apiKey, model, apiBase, 300);
        }

        OpenAiCompatibleClient(String apiKey, String model, String apiBase, int timeoutSeconds) {
            this.apiKey = apiKey == null ? "" : apiKey;
            this.model = (model == null || model.isBlank()) ? "default" : model;
            String base = (apiBase == null || apiBase.isBlank()) ? DEFAULT_BASE : apiBase.replaceAll("/+$", "");
            this.endpoint = base.endsWith("/chat/completions") ? base : base + "/chat/completions";
            this.timeoutSeconds = Math.max(30, timeoutSeconds);
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
        }

        @Override
        public String complete(String prompt) throws IOException {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("temperature", 0.0);
            body.put("max_tokens", 1024);
            body.put("messages", List.of(Map.of("role", "user", "content", prompt)));

            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
            if (!apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey);
            }

            try {
                HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("OpenAI-compat API HTTP " + resp.statusCode() + ": " + truncate(resp.body()));
                }
                JsonNode root = MAPPER.readTree(resp.body());
                JsonNode msg = root.path("choices").path(0).path("message");
                String content = msg.path("content").asText("");
                if (content.isBlank() && msg.has("reasoning_content")) {
                    content = msg.path("reasoning_content").asText("");
                }
                return stripThinkTags(content);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted calling OpenAI-compat API", e);
            }
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 400 ? s : s.substring(0, 400) + "...";
    }
}
