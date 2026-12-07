/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.OfflineToolRuntime;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * MCP tool: {@code graph_psl}
 *
 * <p>Runs Probabilistic Soft Logic (PSL / HL-MRF) MAP inference over the knowledge graph.
 * When connected to a Contextual Intelligence or Kompile server ({@code baseUrl != null}),
 * dispatches over pure-JDK HTTP to {@code /api/attribution/psl/{infer,infer/rules,stats}}.
 * Otherwise runs bounded Java ADMM MAP inference on the portable PSL program archived in the
 * local {@code .kgraph} bundle ({@code reasoning/fol-psl-program.v1.json}).</p>
 */
public class GraphPslTool implements CliTool {

    private final GroundingBackendClient groundingClient;
    private final ObjectMapper objectMapper;

    public GraphPslTool(ObjectMapper objectMapper) {
        this((String) null, objectMapper);
    }

    public GraphPslTool(String baseUrl, ObjectMapper objectMapper) {
        this(new GroundingBackendClient(baseUrl), objectMapper);
    }

    GraphPslTool(GroundingBackendClient groundingClient, ObjectMapper objectMapper) {
        this.groundingClient = groundingClient;
        this.objectMapper = objectMapper;
    }

    @Override
    public String id() { return "graph_psl"; }

    @Override
    public String compactHint() {
        return "Run PSL (Probabilistic Soft Logic) soft-truth inference over the knowledge graph: "
                + "action=infer|rules|stats, optional nodeId/seedNodeIds, rules=[...], evidence={atom: truthIn01}.";
    }

    @Override
    public String description() {
        return "Run Probabilistic Soft Logic (PSL / HL-MRF) MAP inference over the knowledge graph. "
                + "With a Contextual Intelligence or remote Kompile server, supports actions 'infer' "
                + "(default causal-propagation PSL program), 'rules' (custom PSL rules over State/Link/Prior), "
                + "and 'stats' (program grounding statistics). Locally runs bounded Java ADMM inference "
                + "over the archived portable PSL program (reasoning/fol-psl-program.v1.json). "
                + "Returns continuous soft-truth assignments in [0,1], activated rules, and top rule violations.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("action")
                .put("type", "string")
                .put("default", "infer")
                .put("description", "Remote server action: 'infer' (default), 'rules' (evaluate caller-supplied PSL rules), or 'stats'.");
        props.putObject("nodeId")
                .put("type", "string")
                .put("description", "Optional seed node ID to build the PSL subgraph around.");
        ObjectNode seeds = props.putObject("seedNodeIds");
        seeds.put("type", "array").put("description", "Optional list of seed node IDs.");
        seeds.putObject("items").put("type", "string");
        ObjectNode rules = props.putObject("rules");
        rules.put("type", "array").put("description", "Optional custom PSL rule strings (e.g. '1.0: State(X) & Link(X, Y) -> State(Y)').");
        rules.putObject("items").put("type", "string");
        props.putObject("maxDepth")
                .put("type", "integer")
                .put("default", 3)
                .put("description", "Remote subgraph expansion depth (default 3).");
        props.putObject("maxNodes")
                .put("type", "integer")
                .put("default", 100)
                .put("description", "Remote subgraph node cap (default 100).");
        props.putObject("maxIterations")
                .put("type", "integer")
                .put("minimum", 1)
                .put("maximum", 2000)
                .put("default", 2000)
                .put("description", "Local ADMM iteration cap (default 2000).");
        props.putObject("evidence")
                .put("type", "object")
                .put("description", "Optional map of target atom keys or node IDs to soft truth values in [0,1].");
        props.putObject("knowledgeBase")
                .put("type", "string")
                .put("description", "Optional project-local knowledge-base id; omit to use the default folder graph.");
        return schema;
    }

    @Override
    public String permissionKey() { return "graph_psl"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Run PSL inference");
        if (!groundingClient.isAvailable()) {
            return OfflineToolRuntime.execute(id(), params, context, objectMapper);
        }
        return executeRemote(params);
    }

    private ToolResult executeRemote(JsonNode params) {
        try {
            String action = params.path("action").asText("infer").trim().toLowerCase(Locale.ROOT);
            JsonNode rulesNode = params.path("rules");
            if ("infer".equals(action) && rulesNode.isArray() && !rulesNode.isEmpty()) {
                action = "rules";
            }

            List<String> seeds = extractSeeds(params);
            int maxDepth = params.path("maxDepth").asInt(3);
            int maxNodes = params.path("maxNodes").asInt(100);

            if ("stats".equals(action)) {
                StringBuilder path = new StringBuilder("/api/attribution/psl/stats?maxDepth=")
                        .append(maxDepth).append("&maxNodes=").append(maxNodes);
                if (!seeds.isEmpty()) {
                    path.append("&nodeId=").append(URLEncoder.encode(seeds.get(0), StandardCharsets.UTF_8));
                }
                var resp = groundingClient.get(path.toString());
                if (resp.statusCode() != 200) {
                    return ToolResult.error("graph_psl stats failed (HTTP " + resp.statusCode() + "): " + resp.body());
                }
                JsonNode statsJson = objectMapper.readTree(resp.body());
                return ToolResult.success("graph_psl stats",
                        objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(statsJson),
                        Map.of("action", "stats", "stats", objectMapper.convertValue(statsJson, Object.class)));
            }

            ObjectNode body = objectMapper.createObjectNode();
            ArrayNode seedArr = body.putArray("seedNodeIds");
            seeds.forEach(seedArr::add);
            if (params.has("evidence") && params.get("evidence").isObject()) {
                body.set("evidence", params.get("evidence"));
            }
            body.put("maxDepth", maxDepth);
            body.put("maxNodes", maxNodes);

            String endpoint = "/api/attribution/psl/infer";
            if ("rules".equals(action)) {
                endpoint = "/api/attribution/psl/infer/rules";
                ArrayNode ruleArr = body.putArray("rules");
                if (rulesNode.isArray()) {
                    rulesNode.forEach(r -> {
                        if (r.isTextual() && !r.asText().isBlank()) ruleArr.add(r.asText());
                    });
                }
            }

            var resp = groundingClient.post(endpoint, objectMapper.writeValueAsString(body));
            if (resp.statusCode() != 200) {
                return ToolResult.error("graph_psl failed (HTTP " + resp.statusCode() + "): " + resp.body());
            }

            JsonNode result = objectMapper.readTree(resp.body());
            return formatRemoteInferenceResult(seeds, result);
        } catch (Exception e) {
            return ToolResult.error("graph_psl error: " + e.getMessage());
        }
    }

    private ToolResult formatRemoteInferenceResult(List<String> seeds, JsonNode result) {
        JsonNode inferred = result.path("inferredTruth");
        JsonNode titles = result.path("atomToTitle");
        JsonNode rules = result.path("rules");
        JsonNode violations = result.path("topViolations");
        JsonNode stats = result.path("stats");

        List<Map.Entry<String, Double>> ranked = new ArrayList<>();
        if (inferred.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = inferred.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> e = fields.next();
                if (e.getValue().isNumber()) {
                    ranked.add(Map.entry(e.getKey(), e.getValue().asDouble()));
                }
            }
        }
        ranked.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed());

        double topTruth = ranked.isEmpty() ? 0.0 : ranked.get(0).getValue();
        String target = !seeds.isEmpty() ? String.join(", ", seeds) : "knowledge-graph";

        StringBuilder sb = new StringBuilder();
        sb.append("**PSL Soft-Logic Inference** — ").append(target);
        sb.append("\nInferred atoms: ").append(ranked.size());
        if (stats.has("converged")) {
            sb.append(" | Converged: ").append(stats.path("converged").asBoolean());
        }
        if (stats.has("iterations")) {
            sb.append(" | Iterations: ").append(stats.path("iterations").asInt());
        }

        List<String> evidenceLines = new ArrayList<>();
        if (!ranked.isEmpty()) {
            sb.append("\n\nTop soft-truth assignments:");
            int shown = 0;
            for (var entry : ranked) {
                String label = titles.path(entry.getKey()).asText("");
                String line = (label.isBlank() ? entry.getKey() : label + " [" + entry.getKey() + "]")
                        + " = " + String.format(Locale.ROOT, "%.3f", entry.getValue());
                if (shown < 12) {
                    sb.append("\n  - ").append(line);
                }
                if (shown < 8) {
                    evidenceLines.add(line);
                }
                shown++;
            }
        }

        List<String> ruleLines = new ArrayList<>();
        if (rules.isArray() && !rules.isEmpty()) {
            sb.append("\n\nWeighted PSL rules:");
            for (JsonNode r : rules) {
                String text = r.asText("");
                if (!text.isBlank()) {
                    sb.append("\n  - ").append(text);
                    ruleLines.add(text);
                }
            }
        }

        if (violations.isArray() && !violations.isEmpty()) {
            sb.append("\n\nTop rule violations (distance to satisfaction):");
            for (JsonNode v : violations) {
                sb.append("\n  - ").append(v.asText());
            }
        }

        String summary = String.format(Locale.ROOT,
                "PSL soft-logic MAP inference over %s evaluated %d target atoms across %d weighted rules (top soft truth %.0f%%).",
                target, ranked.size(), ruleLines.size(), topTruth * 100.0);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("target", target);
        metadata.put("inferenceMode", "PSL");
        metadata.put("confidence", topTruth);
        metadata.put("naturalLanguageSummary", summary);
        if (!evidenceLines.isEmpty()) metadata.put("evidence", evidenceLines);
        if (!ruleLines.isEmpty()) metadata.put("activatedRules", ruleLines);
        if (violations.isArray() && !violations.isEmpty()) {
            metadata.put("topViolations", objectMapper.convertValue(violations, Object.class));
        }
        if (inferred.isObject()) {
            metadata.put("inferredTruth", objectMapper.convertValue(inferred, Object.class));
        }
        if (stats.isObject()) {
            metadata.put("stats", objectMapper.convertValue(stats, Object.class));
        }
        return ToolResult.success("graph_psl: " + target, sb.toString(), metadata);
    }

    private static List<String> extractSeeds(JsonNode params) {
        List<String> seeds = new ArrayList<>();
        String single = params.path("nodeId").asText("");
        if (!single.isBlank()) {
            seeds.add(single.trim());
        }
        JsonNode arr = params.path("seedNodeIds");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                String v = n.asText("");
                if (!v.isBlank() && !seeds.contains(v.trim())) {
                    seeds.add(v.trim());
                }
            }
        }
        return seeds;
    }
}
