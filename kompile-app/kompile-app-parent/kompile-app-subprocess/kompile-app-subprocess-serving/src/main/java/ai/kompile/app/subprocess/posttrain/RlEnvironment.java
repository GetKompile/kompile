/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess.posttrain;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-turn stateful RL Environment (RLE) SPI and built-in adapters:
 * <ul>
 *   <li>{@code VERIFIER}: single-turn verifiable reward + composite rubrics</li>
 *   <li>{@code SANDBOX_SHELL}: multi-turn coding/shell/file-tool environment running inside per-rollout {@link RlSandbox}</li>
 *   <li>{@code HTTP}: OpenEnv / Prime-Verifiers / Gymnasium HTTP JSON protocol ({@code /reset}, {@code /step}, {@code /score}, {@code /close})</li>
 *   <li>{@code MCP}: native MCP JSON-RPC 2.0 adapter over stdio or HTTP ({@code initialize}, {@code tools/list}, {@code tools/call})</li>
 * </ul>
 */
public final class RlEnvironment {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Pattern TOOL_CALL_TAG = Pattern.compile("<tool_call>\\s*(\\{[\\s\\S]*?\\})\\s*</tool_call>");
    private static final Pattern BASH_FENCE = Pattern.compile("```(?:bash|sh|shell)\\s*\\n([\\s\\S]*?)```");
    private static final Pattern RUN_LINE = Pattern.compile("(?m)^RUN:\\s*(.+)$");

    private RlEnvironment() {
    }

    public record StepResult(
            String observation,
            double stepReward,
            boolean done,
            boolean passed,
            Map<String, Double> criterionScores,
            Map<String, Object> info) {
    }

    public record TurnRecord(
            int turnIndex,
            String role,
            String content,
            boolean policyGenerated,
            int tokenCount,
            double stepReward) {
    }

    public record TrajectoryRecord(
            String taskId,
            String envType,
            String promptPreview,
            List<TurnRecord> turns,
            double totalReward,
            double discountedReturn,
            double advantage,
            boolean passed,
            boolean truncated,
            int policyTokens,
            int envTokens,
            Map<String, Double> criterionScores,
            String detail) {

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskId", taskId);
            m.put("envType", envType);
            m.put("promptPreview", promptPreview);
            m.put("totalReward", totalReward);
            m.put("discountedReturn", discountedReturn);
            m.put("advantage", advantage);
            m.put("passed", passed);
            m.put("truncated", truncated);
            m.put("policyTokens", policyTokens);
            m.put("envTokens", envTokens);
            m.put("turnCount", turns.size());
            m.put("criterionScores", criterionScores);
            m.put("detail", detail);
            List<Map<String, Object>> tList = new ArrayList<>(turns.size());
            for (TurnRecord t : turns) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("turnIndex", t.turnIndex());
                tm.put("role", t.role());
                tm.put("content", t.content());
                tm.put("policyGenerated", t.policyGenerated());
                tm.put("tokenCount", t.tokenCount());
                tm.put("stepReward", t.stepReward());
                tList.add(tm);
            }
            m.put("turns", tList);
            return m;
        }
    }

    public interface Episode extends AutoCloseable {
        /**
         * Optional system/context addendum injected into the initial prompt (e.g., MCP tool list).
         */
        default String initialObservation() {
            return null;
        }

        /**
         * Executes one policy turn/action against the environment and returns the next observation + reward.
         */
        StepResult step(String actionText) throws Exception;

        /**
         * Optional terminal scoring hook invoked after the episode finishes or hits {@code maxTurns}.
         */
        default RlRubrics.RubricResult scoreFinal(String finalCompletion,
                                                  String fullTranscript,
                                                  int generatedTokenCount) {
            return null;
        }

        @Override
        default void close() {
        }
    }

    public interface EnvAdapter extends AutoCloseable {
        String type();

        int maxTurns();

        Episode reset(PostTrainData.RlvrExample task, int rolloutIndex) throws Exception;

        @Override
        default void close() {
        }
    }

    /**
     * Builds the configured {@link EnvAdapter} from {@code alignmentConfig} / {@code environmentConfig}.
     */
    @SuppressWarnings("unchecked")
    public static EnvAdapter create(Map<String, Object> alignCfg, List<RlRubrics.Criterion> rubricCriteria) {
        Map<String, Object> envCfg = alignCfg != null && alignCfg.get("environment") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : (alignCfg != null ? alignCfg : Map.of());

        String rawType = str(envCfg.get("envType"), str(alignCfg != null ? alignCfg.get("envType") : null, "VERIFIER"));
        String envType = rawType.toUpperCase(Locale.ROOT).replace('-', '_');
        int maxTurns = Math.max(1, integer(envCfg.get("maxTurns"),
                integer(alignCfg != null ? alignCfg.get("maxTurns") : null,
                        "VERIFIER".equals(envType) ? 1 : 4)));
        double passThreshold = dbl(envCfg.get("passThreshold"), 0.5);

        return switch (envType) {
            case "SANDBOX", "SANDBOX_SHELL", "CODING_SANDBOX", "SHELL" ->
                    new SandboxShellEnv(envCfg, rubricCriteria, maxTurns, passThreshold);
            case "HTTP", "OPENENV", "GYM_HTTP", "EXTERNAL_HTTP" ->
                    new HttpRlEnv(envCfg, rubricCriteria, maxTurns, passThreshold);
            case "MCP", "MCP_AGENT", "MCP_TOOLS" ->
                    new McpRlEnv(envCfg, rubricCriteria, maxTurns, passThreshold);
            default -> new SingleTurnVerifierEnv(rubricCriteria, passThreshold);
        };
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 1. Single-Turn Verifier / Composite Rubric Environment (default)
    // ──────────────────────────────────────────────────────────────────────────

    static final class SingleTurnVerifierEnv implements EnvAdapter {
        private final List<RlRubrics.Criterion> criteria;
        private final double passThreshold;

        SingleTurnVerifierEnv(List<RlRubrics.Criterion> criteria, double passThreshold) {
            this.criteria = criteria != null ? criteria : List.of();
            this.passThreshold = passThreshold;
        }

        @Override
        public String type() {
            return "VERIFIER";
        }

        @Override
        public int maxTurns() {
            return 1;
        }

        @Override
        public Episode reset(PostTrainData.RlvrExample task, int rolloutIndex) {
            return new Episode() {
                @Override
                public StepResult step(String actionText) {
                    RlRubrics.RubricResult r = RlRubrics.evaluate(
                            criteria, task, actionText, actionText, null, 0, passThreshold);
                    return new StepResult("", r.totalScore(), true, r.passed(), r.criterionScores(),
                            Map.of("detail", r.detail()));
                }

                @Override
                public RlRubrics.RubricResult scoreFinal(String finalCompletion, String fullTranscript, int generatedTokenCount) {
                    return RlRubrics.evaluate(criteria, task, finalCompletion, fullTranscript, null,
                            generatedTokenCount, passThreshold);
                }
            };
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 2. Multi-Turn Isolated Sandbox Shell / Coding Tool Environment
    // ──────────────────────────────────────────────────────────────────────────

    static final class SandboxShellEnv implements EnvAdapter {
        private final Path seedWorkspace;
        private final Map<String, String> seedFiles;
        private final boolean preferBwrap;
        private final boolean disableNetwork;
        private final int commandTimeoutSeconds;
        private final String verifyCommand;
        private final List<RlRubrics.Criterion> criteria;
        private final int maxTurns;
        private final double passThreshold;

        @SuppressWarnings("unchecked")
        SandboxShellEnv(Map<String, Object> cfg,
                        List<RlRubrics.Criterion> criteria,
                        int maxTurns,
                        double passThreshold) {
            String ws = str(cfg.get("workspacePath"), str(cfg.get("seedWorkspace"), null));
            this.seedWorkspace = ws != null && !ws.isBlank() ? Path.of(ws) : null;
            Map<String, String> sf = new LinkedHashMap<>();
            if (cfg.get("seedFiles") instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        sf.put(e.getKey().toString(), e.getValue().toString());
                    }
                }
            }
            this.seedFiles = sf;
            this.preferBwrap = bool(cfg.get("useBubblewrap"), true);
            this.disableNetwork = bool(cfg.get("disableNetwork"), true);
            this.commandTimeoutSeconds = Math.max(1, integer(cfg.get("commandTimeoutSeconds"), 15));
            this.verifyCommand = str(cfg.get("verifyCommand"), str(cfg.get("verifierCommand"), null));
            this.criteria = criteria != null ? criteria : List.of();
            this.maxTurns = Math.max(1, maxTurns);
            this.passThreshold = passThreshold;
        }

        @Override
        public String type() {
            return "SANDBOX_SHELL";
        }

        @Override
        public int maxTurns() {
            return maxTurns;
        }

        @Override
        public Episode reset(PostTrainData.RlvrExample task, int rolloutIndex) throws Exception {
            RlSandbox sandbox = RlSandbox.create(
                    seedWorkspace, seedFiles, preferBwrap, disableNetwork, commandTimeoutSeconds);
            return new Episode() {
                private int turnsUsed = 0;

                @Override
                public String initialObservation() {
                    return "Tools available in isolated sandbox: emit <tool_call>{\"name\":\"shell\",\"arguments\":{\"command\":\"...\"}}</tool_call>, "
                            + "<tool_call>{\"name\":\"write_file\",\"arguments\":{\"path\":\"...\",\"content\":\"...\"}}</tool_call>, "
                            + "<tool_call>{\"name\":\"read_file\",\"arguments\":{\"path\":\"...\"}}</tool_call>, "
                            + "or a ```bash block. Emit your final answer without a tool call to finish.";
                }

                @Override
                public StepResult step(String actionText) throws Exception {
                    turnsUsed++;
                    String text = actionText != null ? actionText : "";
                    ToolInvocation tool = parseToolInvocation(text);
                    if (tool == null) {
                        // Policy emitted a final answer with no tool call
                        return new StepResult("", 0.0, true, false, Map.of(), Map.of("terminatedBy", "final_answer"));
                    }

                    String obs;
                    double stepReward = 0.0;
                    switch (tool.name) {
                        case "shell", "bash", "exec", "run" -> {
                            String cmd = tool.args.getOrDefault("command", tool.args.getOrDefault("cmd", ""));
                            RlSandbox.ExecResult res = sandbox.execShell(cmd, Map.of(), null);
                            obs = "exit_code=" + res.exitCode() + "\n" + res.combinedOutput();
                            stepReward = (!res.timedOut() && res.exitCode() == 0) ? 0.05 : -0.02;
                        }
                        case "write_file", "write" -> {
                            String p = tool.args.getOrDefault("path", "");
                            String c = tool.args.getOrDefault("content", "");
                            try {
                                sandbox.writeFile(p, c);
                                obs = "Wrote " + p + " (" + c.length() + " chars)";
                                stepReward = 0.05;
                            } catch (Exception e) {
                                obs = "write_file error: " + e.getMessage();
                                stepReward = -0.05;
                            }
                        }
                        case "read_file", "read" -> {
                            String p = tool.args.getOrDefault("path", "");
                            try {
                                obs = sandbox.readFile(p);
                                stepReward = 0.02;
                            } catch (Exception e) {
                                obs = "read_file error: " + e.getMessage();
                                stepReward = -0.02;
                            }
                        }
                        default -> {
                            obs = "Unknown sandbox tool: " + tool.name;
                            stepReward = -0.05;
                        }
                    }

                    boolean done = turnsUsed >= maxTurns || text.contains("<final>");
                    return new StepResult(obs, stepReward, done, false, Map.of(),
                            Map.of("tool", tool.name, "turn", turnsUsed));
                }

                @Override
                public RlRubrics.RubricResult scoreFinal(String finalCompletion, String fullTranscript, int generatedTokenCount) {
                    List<RlRubrics.Criterion> effectiveCriteria = new ArrayList<>(criteria);
                    if (effectiveCriteria.isEmpty() && verifyCommand != null && !verifyCommand.isBlank()) {
                        effectiveCriteria.add(new RlRubrics.Criterion(
                                "sandbox_tests", "SANDBOX_COMMAND", 1.0, null, verifyCommand,
                                List.of(), null, null, null, null, 0));
                    }
                    if (!effectiveCriteria.isEmpty()) {
                        return RlRubrics.evaluate(effectiveCriteria, task, finalCompletion, fullTranscript,
                                sandbox, generatedTokenCount, passThreshold);
                    }
                    PostTrainVerifiers.VerificationResult vr = PostTrainVerifiers.verify(task, finalCompletion);
                    return new RlRubrics.RubricResult(vr.score(), vr.passed(),
                            Map.of(vr.verifierUsed().toLowerCase(Locale.ROOT), vr.score()), vr.detail());
                }

                @Override
                public void close() {
                    sandbox.close();
                }
            };
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 3. External HTTP RL Environment (OpenEnv / Prime Verifiers / Gym HTTP)
    // ──────────────────────────────────────────────────────────────────────────

    static final class HttpRlEnv implements EnvAdapter {
        private final String baseUrl;
        private final String authHeader;
        private final int timeoutSeconds;
        private final List<RlRubrics.Criterion> criteria;
        private final int maxTurns;
        private final double passThreshold;

        HttpRlEnv(Map<String, Object> cfg,
                  List<RlRubrics.Criterion> criteria,
                  int maxTurns,
                  double passThreshold) {
            String url = str(cfg.get("httpUrl"), str(cfg.get("endpointUrl"), str(cfg.get("url"), "")));
            this.baseUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            String tokenEnv = str(cfg.get("authTokenEnv"), null);
            String token = tokenEnv != null ? System.getenv(tokenEnv) : str(cfg.get("authToken"), null);
            this.authHeader = (token != null && !token.isBlank()) ? "Bearer " + token : null;
            this.timeoutSeconds = Math.max(2, integer(cfg.get("timeoutSeconds"), 30));
            this.criteria = criteria != null ? criteria : List.of();
            this.maxTurns = Math.max(1, maxTurns);
            this.passThreshold = passThreshold;
        }

        @Override
        public String type() {
            return "HTTP";
        }

        @Override
        public int maxTurns() {
            return maxTurns;
        }

        @Override
        public Episode reset(PostTrainData.RlvrExample task, int rolloutIndex) throws Exception {
            if (baseUrl.isBlank()) {
                throw new IllegalArgumentException("HTTP RL environment requires httpUrl/endpointUrl");
            }
            Map<String, Object> resetReq = new LinkedHashMap<>();
            resetReq.put("prompt", task.promptText());
            if (task.expected() != null) resetReq.put("expected", task.expected());
            resetReq.put("rolloutIndex", rolloutIndex);

            JsonNode resetResp = postJson(baseUrl + "/reset", resetReq);
            String episodeId = resetResp.path("episode_id").asText(
                    resetResp.path("episodeId").asText(resetResp.path("session_id").asText("")));
            String initialObs = resetResp.path("observation").asText(resetResp.path("obs").asText(""));

            return new Episode() {
                private double lastScore = 0.0;
                private boolean lastPassed = false;
                private Map<String, Double> lastCriteria = Map.of();

                @Override
                public String initialObservation() {
                    return initialObs.isBlank() ? null : initialObs;
                }

                @Override
                public StepResult step(String actionText) throws Exception {
                    Map<String, Object> stepReq = new LinkedHashMap<>();
                    if (!episodeId.isBlank()) {
                        stepReq.put("episode_id", episodeId);
                        stepReq.put("episodeId", episodeId);
                    }
                    stepReq.put("action", actionText != null ? actionText : "");

                    JsonNode resp = postJson(baseUrl + "/step", stepReq);
                    String obs = resp.path("observation").asText(resp.path("obs").asText(""));
                    double reward = resp.path("reward").asDouble(resp.path("score").asDouble(0.0));
                    boolean done = resp.path("done").asBoolean(resp.path("terminated").asBoolean(false))
                            || resp.path("truncated").asBoolean(false);
                    boolean passed = resp.path("passed").asBoolean(reward >= passThreshold);

                    Map<String, Double> crit = new LinkedHashMap<>();
                    if (resp.has("criteria") && resp.get("criteria").isObject()) {
                        resp.get("criteria").fields().forEachRemaining(e -> crit.put(e.getKey(), e.getValue().asDouble(0.0)));
                    } else if (resp.has("metrics") && resp.get("metrics").isObject()) {
                        resp.get("metrics").fields().forEachRemaining(e -> {
                            if (e.getValue().isNumber()) crit.put(e.getKey(), e.getValue().asDouble(0.0));
                        });
                    }
                    if (done) {
                        lastScore = reward;
                        lastPassed = passed;
                        lastCriteria = crit;
                    }
                    return new StepResult(obs, reward, done, passed, crit, Map.of("episodeId", episodeId));
                }

                @Override
                public RlRubrics.RubricResult scoreFinal(String finalCompletion, String fullTranscript, int generatedTokenCount) {
                    if (!criteria.isEmpty()) {
                        RlRubrics.RubricResult rubric = RlRubrics.evaluate(
                                criteria, task, finalCompletion, fullTranscript, null, generatedTokenCount, passThreshold);
                        Map<String, Double> merged = new LinkedHashMap<>(lastCriteria);
                        merged.putAll(rubric.criterionScores());
                        double blended = lastScore > 0.0 ? 0.5 * lastScore + 0.5 * rubric.totalScore() : rubric.totalScore();
                        return new RlRubrics.RubricResult(blended, blended >= passThreshold || lastPassed, merged, rubric.detail());
                    }
                    Map<String, Double> crit = lastCriteria.isEmpty() ? Map.of("env_reward", lastScore) : lastCriteria;
                    return new RlRubrics.RubricResult(lastScore, lastPassed, crit, "http-env");
                }

                @Override
                public void close() {
                    if (episodeId == null || episodeId.isBlank()) return;
                    try {
                        postJson(baseUrl + "/close", Map.of("episode_id", episodeId, "episodeId", episodeId));
                    } catch (Exception ignored) {
                    }
                }
            };
        }

        private JsonNode postJson(String url, Map<String, Object> body) throws Exception {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
            if (authHeader != null) b.header("Authorization", authHeader);
            HttpResponse<String> resp = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("HTTP RL environment " + url + " returned HTTP " + resp.statusCode() + ": " + resp.body());
            }
            return resp.body() != null && !resp.body().isBlank() ? MAPPER.readTree(resp.body()) : MAPPER.createObjectNode();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // 4. Native MCP JSON-RPC 2.0 RL Environment (stdio or HTTP MCP server)
    // ──────────────────────────────────────────────────────────────────────────

    static final class McpRlEnv implements EnvAdapter {
        private final String mcpUrl;
        private final List<String> mcpCommand;
        private final int timeoutSeconds;
        private final List<RlRubrics.Criterion> criteria;
        private final int maxTurns;
        private final double passThreshold;
        private final AtomicLong rpcId = new AtomicLong(1);

        McpRlEnv(Map<String, Object> cfg,
                 List<RlRubrics.Criterion> criteria,
                 int maxTurns,
                 double passThreshold) {
            this.mcpUrl = str(cfg.get("mcpUrl"), str(cfg.get("httpUrl"), null));
            List<String> cmd = new ArrayList<>();
            if (cfg.get("mcpCommand") instanceof List<?> list) {
                for (Object o : list) if (o != null && !o.toString().isBlank()) cmd.add(o.toString());
            } else if (cfg.get("mcpCommand") instanceof String s && !s.isBlank()) {
                for (String tok : s.trim().split("\\s+")) cmd.add(tok);
            }
            this.mcpCommand = cmd;
            this.timeoutSeconds = Math.max(2, integer(cfg.get("timeoutSeconds"), 30));
            this.criteria = criteria != null ? criteria : List.of();
            this.maxTurns = Math.max(1, maxTurns);
            this.passThreshold = passThreshold;
        }

        @Override
        public String type() {
            return "MCP";
        }

        @Override
        public int maxTurns() {
            return maxTurns;
        }

        @Override
        public Episode reset(PostTrainData.RlvrExample task, int rolloutIndex) throws Exception {
            McpSession session = (mcpUrl != null && !mcpUrl.isBlank())
                    ? new HttpMcpSession(mcpUrl, timeoutSeconds, rpcId)
                    : new StdioMcpSession(mcpCommand);
            session.initialize();
            List<String> toolDescriptions = session.listToolSummaries();
            String toolsHeader = toolDescriptions.isEmpty()
                    ? "MCP session connected. Emit <tool_call>{\"name\":\"...\",\"arguments\":{...}}</tool_call>."
                    : "MCP tools available: " + String.join(", ", toolDescriptions)
                      + ". Emit <tool_call>{\"name\":\"...\",\"arguments\":{...}}</tool_call> to call a tool, or reply directly to finish.";

            return new Episode() {
                private int turns = 0;

                @Override
                public String initialObservation() {
                    return toolsHeader;
                }

                @Override
                public StepResult step(String actionText) throws Exception {
                    turns++;
                    ToolInvocation inv = parseToolInvocation(actionText);
                    if (inv == null) {
                        return new StepResult("", 0.0, true, false, Map.of(), Map.of("terminatedBy", "final_answer"));
                    }
                    Map<String, Object> rawArgs = inv.rawArgs != null ? inv.rawArgs : new LinkedHashMap<>(inv.args);
                    JsonNode result = session.callTool(inv.name, rawArgs);
                    boolean isError = result.path("isError").asBoolean(false);
                    String obs = extractMcpContent(result);
                    double stepReward = isError ? -0.05 : 0.05;
                    boolean done = turns >= maxTurns || (actionText != null && actionText.contains("<final>"));
                    return new StepResult(obs, stepReward, done, false, Map.of(),
                            Map.of("mcpTool", inv.name, "isError", isError));
                }

                @Override
                public RlRubrics.RubricResult scoreFinal(String finalCompletion, String fullTranscript, int generatedTokenCount) {
                    return RlRubrics.evaluate(criteria, task, finalCompletion, fullTranscript, null,
                            generatedTokenCount, passThreshold);
                }

                @Override
                public void close() {
                    session.close();
                }
            };
        }

        private interface McpSession extends AutoCloseable {
            void initialize() throws Exception;
            List<String> listToolSummaries() throws Exception;
            JsonNode callTool(String name, Map<String, Object> arguments) throws Exception;
            @Override
            void close();
        }

        private static final class HttpMcpSession implements McpSession {
            private final String url;
            private final int timeoutSeconds;
            private final AtomicLong ids;

            HttpMcpSession(String url, int timeoutSeconds, AtomicLong ids) {
                this.url = url;
                this.timeoutSeconds = timeoutSeconds;
                this.ids = ids;
            }

            @Override
            public void initialize() throws Exception {
                rpc("initialize", Map.of(
                        "protocolVersion", "2024-11-05",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "kompile-rle", "version", "1.0")));
            }

            @Override
            public List<String> listToolSummaries() throws Exception {
                JsonNode res = rpc("tools/list", Map.of());
                List<String> out = new ArrayList<>();
                for (JsonNode t : res.path("tools")) {
                    String n = t.path("name").asText("");
                    if (!n.isBlank()) out.add(n);
                }
                return out;
            }

            @Override
            public JsonNode callTool(String name, Map<String, Object> arguments) throws Exception {
                return rpc("tools/call", Map.of("name", name, "arguments", arguments != null ? arguments : Map.of()));
            }

            private JsonNode rpc(String method, Map<String, Object> params) throws Exception {
                Map<String, Object> payload = Map.of(
                        "jsonrpc", "2.0",
                        "id", ids.getAndIncrement(),
                        "method", method,
                        "params", params);
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(timeoutSeconds))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IOException("MCP HTTP " + method + " failed with status " + resp.statusCode());
                }
                JsonNode node = MAPPER.readTree(resp.body());
                return node.has("result") ? node.get("result") : node;
            }

            @Override
            public void close() {
            }
        }

        private static final class StdioMcpSession implements McpSession {
            private final Process proc;
            private final BufferedWriter writer;
            private final BufferedReader reader;
            private final AtomicLong ids = new AtomicLong(1);

            StdioMcpSession(List<String> command) throws IOException {
                if (command == null || command.isEmpty()) {
                    throw new IllegalArgumentException("MCP stdio RL environment requires mcpCommand or mcpUrl");
                }
                ProcessBuilder pb = new ProcessBuilder(command);
                this.proc = pb.start();
                this.writer = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
                this.reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            }

            @Override
            public void initialize() throws Exception {
                rpc("initialize", Map.of(
                        "protocolVersion", "2024-11-05",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of("name", "kompile-rle", "version", "1.0")));
            }

            @Override
            public List<String> listToolSummaries() throws Exception {
                JsonNode res = rpc("tools/list", Map.of());
                List<String> out = new ArrayList<>();
                for (JsonNode t : res.path("tools")) {
                    String n = t.path("name").asText("");
                    if (!n.isBlank()) out.add(n);
                }
                return out;
            }

            @Override
            public JsonNode callTool(String name, Map<String, Object> arguments) throws Exception {
                return rpc("tools/call", Map.of("name", name, "arguments", arguments != null ? arguments : Map.of()));
            }

            private synchronized JsonNode rpc(String method, Map<String, Object> params) throws Exception {
                long id = ids.getAndIncrement();
                Map<String, Object> payload = Map.of(
                        "jsonrpc", "2.0",
                        "id", id,
                        "method", method,
                        "params", params);
                writer.write(MAPPER.writeValueAsString(payload));
                writer.newLine();
                writer.flush();
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || !line.startsWith("{")) continue;
                    JsonNode node = MAPPER.readTree(line);
                    if (node.has("id") && node.get("id").asLong(-1) == id) {
                        return node.has("result") ? node.get("result") : node;
                    }
                }
                throw new IOException("MCP stdio server closed before answering " + method);
            }

            @Override
            public void close() {
                try {
                    writer.close();
                } catch (IOException ignored) {
                }
                proc.destroyForcibly();
            }
        }

        private static String extractMcpContent(JsonNode result) {
            if (result == null) return "";
            if (result.has("content") && result.get("content").isArray()) {
                StringBuilder sb = new StringBuilder();
                for (JsonNode item : result.get("content")) {
                    if (item.has("text")) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(item.get("text").asText(""));
                    }
                }
                if (sb.length() > 0) return sb.toString();
            }
            return result.toString();
        }
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Tool invocation parser shared by Sandbox & MCP adapters
    // ──────────────────────────────────────────────────────────────────────────

    static final class ToolInvocation {
        final String name;
        final Map<String, String> args;
        final Map<String, Object> rawArgs;

        ToolInvocation(String name, Map<String, String> args, Map<String, Object> rawArgs) {
            this.name = name;
            this.args = args;
            this.rawArgs = rawArgs;
        }
    }

    @SuppressWarnings("unchecked")
    static ToolInvocation parseToolInvocation(String text) {
        if (text == null || text.isBlank()) return null;
        Matcher m = TOOL_CALL_TAG.matcher(text);
        if (m.find()) {
            try {
                JsonNode node = MAPPER.readTree(m.group(1));
                String name = node.path("name").asText(node.path("tool").asText(""));
                if (!name.isBlank()) {
                    Map<String, String> strArgs = new LinkedHashMap<>();
                    Map<String, Object> rawArgs = new LinkedHashMap<>();
                    JsonNode a = node.has("arguments") ? node.get("arguments") : node.path("args");
                    if (a != null && a.isObject()) {
                        rawArgs = MAPPER.convertValue(a, LinkedHashMap.class);
                        a.fields().forEachRemaining(e -> strArgs.put(e.getKey(),
                                e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString()));
                    }
                    return new ToolInvocation(name.trim().toLowerCase(Locale.ROOT), strArgs, rawArgs);
                }
            } catch (Exception ignored) {
            }
        }
        Matcher bash = BASH_FENCE.matcher(text);
        if (bash.find()) {
            String cmd = bash.group(1).trim();
            if (!cmd.isEmpty()) {
                return new ToolInvocation("shell", Map.of("command", cmd), Map.of("command", cmd));
            }
        }
        Matcher run = RUN_LINE.matcher(text);
        if (run.find()) {
            String cmd = run.group(1).trim();
            if (!cmd.isEmpty()) {
                return new ToolInvocation("shell", Map.of("command", cmd), Map.of("command", cmd));
            }
        }
        return null;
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

    private static boolean bool(Object v, boolean def) {
        if (v instanceof Boolean b) return b;
        if (v != null) return Boolean.parseBoolean(v.toString().trim());
        return def;
    }
}
