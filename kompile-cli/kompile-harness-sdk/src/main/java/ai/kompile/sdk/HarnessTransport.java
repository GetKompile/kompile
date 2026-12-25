/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.BiConsumer;

/**
 * Low-level transport abstraction underneath {@link KompileHarness}.
 * Implemented by {@link HttpTransport} (HTTP/SSE) and {@link InProcessTransport} (zero-network JVM).
 */
public interface HarnessTransport extends AutoCloseable {

    JsonNode request(String method, String path, JsonNode body);

    void streamPost(String path, JsonNode body, BiConsumer<String, JsonNode> onEvent);

    ObjectMapper mapper();

    @Override
    default void close() {
    }

    /** Pure-JDK HTTP/SSE transport talking to {@code kompile serve --port}. */
    final class HttpTransport implements HarnessTransport {
        private final String baseUrl;
        private final String bearerToken;
        private final ObjectMapper mapper;
        private final HttpClient http;

        public HttpTransport(String baseUrl, String bearerToken, ObjectMapper mapper) {
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalArgumentException("baseUrl is required");
            }
            this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
            this.bearerToken = bearerToken;
            this.mapper = mapper != null ? mapper : new ObjectMapper();
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        }

        @Override
        public ObjectMapper mapper() {
            return mapper;
        }

        @Override
        public JsonNode request(String method, String path, JsonNode body) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .timeout(Duration.ofMinutes(5));
                if (bearerToken != null && !bearerToken.isBlank()) {
                    b.header("Authorization", "Bearer " + bearerToken.trim());
                }
                if (body != null) {
                    b.header("Content-Type", "application/json");
                    b.method(method, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
                } else {
                    b.method(method, HttpRequest.BodyPublishers.noBody());
                }
                HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                JsonNode parsed = resp.body() == null || resp.body().isBlank()
                        ? mapper.createObjectNode()
                        : mapper.readTree(resp.body());
                if (resp.statusCode() >= 400) {
                    String err = parsed.path("error").asText("HTTP " + resp.statusCode());
                    throw new IllegalStateException("Kompile Harness error (" + resp.statusCode() + "): " + err);
                }
                return parsed;
            } catch (IOException e) {
                throw new RuntimeException("Kompile Harness request failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Kompile Harness request interrupted", e);
            }
        }

        @Override
        public void streamPost(String path, JsonNode body, BiConsumer<String, JsonNode> onEvent) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream");
                if (bearerToken != null && !bearerToken.isBlank()) {
                    b.header("Authorization", "Bearer " + bearerToken.trim());
                }
                b.POST(HttpRequest.BodyPublishers.ofString(
                        body == null ? "{}" : mapper.writeValueAsString(body)));
                HttpResponse<InputStream> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() >= 400) {
                    String errBody = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                    throw new IllegalStateException("Kompile Harness stream error (" + resp.statusCode() + "): " + errBody);
                }
                try (BufferedReader br = new BufferedReader(new InputStreamReader(resp.body(), StandardCharsets.UTF_8))) {
                    String eventType = "message";
                    StringBuilder dataBuf = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (dataBuf.length() > 0) {
                                JsonNode parsed = mapper.readTree(dataBuf.toString());
                                onEvent.accept(eventType, parsed);
                                dataBuf.setLength(0);
                                eventType = "message";
                            }
                        } else if (line.startsWith(":")) {
                            // SSE keepalive comment
                        } else if (line.startsWith("event:")) {
                            eventType = line.substring(6).trim();
                        } else if (line.startsWith("data:")) {
                            if (dataBuf.length() > 0) dataBuf.append('\n');
                            dataBuf.append(line.substring(5).trim());
                        }
                    }
                    if (dataBuf.length() > 0) {
                        onEvent.accept(eventType, mapper.readTree(dataBuf.toString()));
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException("Kompile Harness stream failed: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Kompile Harness stream interrupted", e);
            }
        }
    }

    /** Zero-network in-process transport delegating straight to {@code HarnessRuntimeService}. */
    final class InProcessTransport implements HarnessTransport {
        private final ai.kompile.cli.main.harness.HarnessRuntimeService runtime;
        private final ObjectMapper mapper;

        public InProcessTransport(ai.kompile.cli.main.harness.HarnessRuntimeService runtime) {
            this.runtime = runtime;
            this.mapper = runtime.mapper();
        }

        @Override
        public ObjectMapper mapper() {
            return mapper;
        }

        @Override
        public JsonNode request(String method, String path, JsonNode body) {
            String sub = path.startsWith("/v1") ? path.substring(3) : path;
            String[] parts = sub.startsWith("/") ? sub.substring(1).split("/") : sub.split("/");
            if (parts.length == 1 && "health".equals(parts[0]) && "GET".equals(method)) {
                ObjectNode out = mapper.createObjectNode();
                out.put("status", "ok").put("apiVersion", "v1").put("mode", "in-process");
                return out;
            }
            if ("agents".equals(parts[0])) {
                if (parts.length == 1 && "GET".equals(method)) {
                    ObjectNode out = mapper.createObjectNode();
                    out.set("agents", mapper.valueToTree(runtime.listAgents()));
                    return out;
                }
                if (parts.length == 1 && "POST".equals(method)) {
                    var spec = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.AgentSpec.class);
                    return mapper.valueToTree(runtime.registerAgent(spec));
                }
                if (parts.length == 2 && "DELETE".equals(method)) {
                    return mapper.createObjectNode().put("deleted", runtime.deleteAgent(parts[1]));
                }
                if (parts.length == 3 && "generate".equals(parts[2]) && "POST".equals(method)) {
                    var req = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.AgentRunRequest.class);
                    return mapper.valueToTree(runtime.generate(parts[1], req));
                }
            }
            if ("runs".equals(parts[0]) && parts.length == 3 && "POST".equals(method)) {
                if ("tool-results".equals(parts[2])) {
                    var subReq = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.ToolResultSubmission.class);
                    return mapper.createObjectNode().put("accepted", runtime.submitToolResult(parts[1], subReq));
                }
                if ("hook-results".equals(parts[2])) {
                    var subReq = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.HookResultSubmission.class);
                    return mapper.createObjectNode().put("accepted", runtime.submitHookResult(parts[1], subReq));
                }
                if ("cancel".equals(parts[2])) {
                    return mapper.createObjectNode().put("cancelled", runtime.cancelRun(parts[1]));
                }
            }
            if ("tools".equals(parts[0])) {
                if (parts.length == 1 && "GET".equals(method)) {
                    ObjectNode out = mapper.createObjectNode();
                    out.set("tools", mapper.valueToTree(runtime.listTools()));
                    return out;
                }
                if (parts.length == 3 && "call".equals(parts[2]) && "POST".equals(method)) {
                    JsonNode args = body != null && body.has("args") ? body.get("args") : body;
                    String sid = body != null ? body.path("sessionId").asText(null) : null;
                    return runtime.callTool(parts[1], args, sid);
                }
            }
            if ("workflows".equals(parts[0])) {
                var wf = runtime.workflows();
                if (parts.length == 1 && "POST".equals(method)) {
                    var spec = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.WorkflowSpec.class);
                    return mapper.valueToTree(wf.registerWorkflow(spec));
                }
                if (parts.length == 1 && "GET".equals(method)) {
                    ObjectNode out = mapper.createObjectNode();
                    out.set("workflows", mapper.valueToTree(wf.listWorkflows()));
                    return out;
                }
                if ("runs".equals(parts[1])) {
                    if (parts.length == 3 && "hybrid".equals(parts[2]) && "POST".equals(method)) {
                        return mapper.valueToTree(wf.startHybridRun(body.path("workflowId").asText(), body.get("input")));
                    }
                    if (parts.length == 3 && "GET".equals(method)) {
                        return mapper.valueToTree(wf.getRun(parts[2]));
                    }
                    if (parts.length == 4 && "POST".equals(method)) {
                        String runId = parts[2];
                        return switch (parts[3]) {
                            case "resume" -> mapper.valueToTree(wf.resumeRun(runId, body.has("resumeData") ? body.get("resumeData") : body));
                            case "checkpoint" -> mapper.valueToTree(wf.checkpointHybridStep(
                                    runId, body.path("stepId").asText(), body.path("status").asText("completed"),
                                    body.get("output"), body.has("error") && !body.get("error").isNull() ? body.get("error").asText() : null));
                            case "suspend" -> mapper.valueToTree(wf.suspendHybridRun(
                                    runId, body.path("stepId").asText(), body.has("payload") ? body.get("payload") : body.get("suspendPayload")));
                            case "complete" -> mapper.valueToTree(wf.completeHybridRun(
                                    runId, body.get("output"), body.has("error") && !body.get("error").isNull() ? body.get("error").asText() : null));
                            case "cancel" -> mapper.valueToTree(wf.cancelRun(runId));
                            default -> throw new IllegalArgumentException("Unsupported workflow action: " + parts[3]);
                        };
                    }
                } else if (parts.length == 3 && "runs".equals(parts[2]) && "POST".equals(method)) {
                    JsonNode input = body != null && body.has("input") ? body.get("input") : body;
                    return mapper.valueToTree(wf.startDeclarativeRun(parts[1], input));
                }
            }
            if ("memory".equals(parts[0]) && parts.length == 2 && "POST".equals(method)) {
                return switch (parts[1]) {
                    case "recall" -> runtime.memoryRecall(body.path("query").asText(""),
                            body.has("topK") ? body.get("topK").asInt() : null,
                            body.has("includeHarnesses") ? body.get("includeHarnesses").asBoolean() : null,
                            body.has("includePeers") ? body.get("includePeers").asBoolean() : null);
                    case "save" -> runtime.memorySave(body.path("name").asText(null), body.path("content").asText(""),
                            body.path("memoryType").asText("project"), body.path("scope").asText("project"), null);
                    case "search" -> runtime.memorySearch(body.path("query").asText(""),
                            body.has("topK") ? body.get("topK").asInt() : null);
                    default -> throw new IllegalArgumentException("Unknown memory action: " + parts[1]);
                };
            }
            if ("graph".equals(parts[0]) && parts.length == 2 && "POST".equals(method)) {
                String fs = body.has("factSheetId") ? body.get("factSheetId").asText(null) : null;
                return switch (parts[1]) {
                    case "verify" -> runtime.graphVerify(body.path("atom").asText(""), fs);
                    case "query" -> runtime.graphQuery(body.get("conjuncts"), fs);
                    case "explain" -> runtime.graphExplain(body.path("atom").asText(""), fs);
                    default -> throw new IllegalArgumentException("Unknown graph action: " + parts[1]);
                };
            }
            if ("rag".equals(parts[0]) && parts.length == 2 && "search".equals(parts[1])) {
                return runtime.ragSearch(body.path("query").asText(""), body.has("topK") ? body.get("topK").asInt() : null);
            }
            if ("guardrails".equals(parts[0])) {
                if ("GET".equals(method)) return mapper.valueToTree(runtime.getGuardrails());
                var policy = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.GuardrailPolicy.class);
                return mapper.valueToTree(runtime.setGuardrails(policy));
            }
            if ("evals".equals(parts[0]) && parts.length == 2 && "score".equals(parts[1])) {
                var req = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.EvalScoreRequest.class);
                return mapper.valueToTree(runtime.scoreEval(req));
            }
            throw new IllegalArgumentException("Unsupported in-process path: " + method + " " + path);
        }

        @Override
        public void streamPost(String path, JsonNode body, BiConsumer<String, JsonNode> onEvent) {
            String sub = path.startsWith("/v1") ? path.substring(3) : path;
            String[] parts = sub.startsWith("/") ? sub.substring(1).split("/") : sub.split("/");
            if (parts.length == 3 && "agents".equals(parts[0]) && "stream".equals(parts[2])) {
                var req = mapper.convertValue(body, ai.kompile.cli.main.harness.HarnessModels.AgentRunRequest.class);
                var run = runtime.startRun(parts[1], req, onEvent::accept);
                run.completion().join();
                return;
            }
            throw new IllegalArgumentException("Unsupported in-process stream path: " + path);
        }
    }
}
