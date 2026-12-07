/*
 * Copyright 2025 Kompile Inc.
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
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Map;

/**
 * MCP tool: {@code graph_reason}
 *
 * <p>One-call explanation of an entity or fact. With a remote server URL it wraps
 * {@code POST /api/explain}, and the server picks the reasoning approach from the shape of
 * the {@code target}:</p>
 * <ul>
 *   <li>Bare entity id (e.g. {@code "Alice Smith"}) → structural + semantic analysis</li>
 *   <li>Fact / predicate form (e.g. {@code "isEmployedBy(Alice, Acme)"}) → KB derivation trace</li>
 *   <li>{@code causal:<target>} prefix → causal attribution chains</li>
 * </ul>
 *
 * <p>Without one, {@link LocalProjectGraphBackend#reason} answers from the folder's graph with
 * a {@code graph_reasoning_query} lookup: a fact becomes VERIFY, anything else DESCRIBE, and the
 * output is that query's evidence, labelled learned scores and trace. Nothing is inferred or
 * re-scored locally, and a {@code causal:} prefix is reported and dropped.</p>
 *
 * <p>The LLM is never exposed to the internal reasoning engine names (MEBN, PSL, SSBN,
 * GROUNDING, HYBRID, CAUSAL). The remote output translates everything into plain English:
 * confidence → words, derivation tree → readable trace, evidence → bulleted list,
 * activated rules → reasoning steps.</p>
 *
 * <p>Server-side {@code TraceHumanizer} already converts atom keys → entity display titles
 * and rule strings → human-readable sentences for GROUNDING and PSL modes. This tool
 * passes those humanized strings through without further processing.</p>
 */
public class GraphReasonTool implements CliTool {

    private final GroundingBackendClient groundingClient;
    private final ObjectMapper objectMapper;
    private LocalProjectGraphBackend localBackend;

    public GraphReasonTool(String baseUrl, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.groundingClient = new GroundingBackendClient(baseUrl);
    }

    /** Visible for testing — lets a {@code MockRestServiceServer} intercept HTTP calls. */
    GraphReasonTool(GroundingBackendClient groundingClient, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.groundingClient = groundingClient;
    }

    private LocalProjectGraphBackend localBackend() {
        LocalProjectGraphBackend backend = this.localBackend;
        if (backend == null) {
            backend = new LocalProjectGraphBackend(objectMapper);
            this.localBackend = backend;
        }
        return backend;
    }

    @Override
    public String id() { return "graph_reason"; }

    @Override
    public String compactHint() {
        return "Explain one entity or fact: predicate(subject, object) is verified, else described. "
                + "Returns verdict, evidence, trace. Locally a lookup: stored graph, no new inference.";
    }

    @Override
    public String description() {
        return "Explain or check one entity or fact in the knowledge graph. " +
                "A fact written as predicate(subject, object) is verified; anything else is described as an entity. " +
                "Returns the evidence-based verdict, the supporting evidence and the reasoning trace. " +
                "Runs against the project-local graph unless a remote URL is explicitly configured. " +
                "Locally it is a lookup: it reads the stored graph and the last learning pass " +
                "(learning runs during crawls), runs no new inference and never changes confidences; " +
                "each evidence relation shows its confidence, attributes and any learned score, labelled learnedScore. " +
                "Use graph_reasoning_query for paths, WHY/WHY_NOT and the other operations. " +
                "A configured remote server picks the explanation approach, adds a confidence level in words " +
                "and also answers 'causal:<event>' targets. " +
                "Optional chatModel.provider/modelId adds host-native interpretation without changing engine evidence or verdicts.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        GraphChatSupport.addSchema(props);

        props.putObject("target")
                .put("type", "string")
                .put("description", "The entity or fact to explain. " +
                        "A fact 'predicate(subject, object)' such as 'isEmployedBy(Alice, Acme)' is verified; " +
                        "anything else ('Alice Smith', 'node_42') is described as an entity. " +
                        "'causal:<event>' (e.g. 'causal:revenue_decline_q3') gets causal attribution only from " +
                        "a configured remote server; locally the rest of the target is verified or described.");
        props.putObject("factSheetId")
                .put("type", "integer")
                .put("description", "Optional remote/legacy graph selector; omit locally to use the current folder's knowledge base.");
        props.putObject("depth")
                .put("type", "integer")
                .put("description", "Remote server only: how many reasoning steps deep to trace. " +
                        "Default: 3. Maximum: 5. The project-local lookup ignores it.")
                .put("default", 3);

        schema.putArray("required").add("target");
        return schema;
    }

    @Override
    public String permissionKey() { return "graph_reason"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Reason over knowledge graph");
        return GraphChatSupport.execute(id(), params, context, objectMapper, p -> executeGraph(p, context));
    }

    private ToolResult executeGraph(JsonNode params, ToolContext context) {
        String target = params.path("target").asText("");
        if (target.isBlank()) {
            return ToolResult.error("target is required");
        }

        if (!groundingClient.isAvailable()) {
            if (!InstalledCliExtensions.isLocalRuntimePresent()) {
                return ToolResult.error(OptionalToolAvailability.unavailableOrDefault(id()));
            }
            return localBackend().reason(params, context);
        }

        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("target", target);
            // Forward optional scope/depth params but never a mode — auto-routing only
            if (!params.path("factSheetId").isMissingNode()) body.set("factSheetId", params.get("factSheetId"));
            if (!params.path("depth").isMissingNode())       body.set("depth", params.get("depth"));

            var resp = groundingClient.post("/api/explain",
                    objectMapper.writeValueAsString(body));

            if (resp.statusCode() != 200) {
                return ToolResult.error("graph_reason failed (HTTP " + resp.statusCode() + "): "
                        + extractError(resp.body()));
            }

            JsonNode result   = objectMapper.readTree(resp.body());
            String verdict    = result.path("verdict").asText("");
            double conf       = result.path("confidence").asDouble(0.0);
            String mode       = result.path("inferenceMode").asText("");
            String summary    = result.path("naturalLanguageSummary").asText("");
            String derivation = result.path("derivationTreeJson").asText(null);
            JsonNode evidence = result.path("evidence");
            JsonNode rules    = result.path("activatedRules");

            Map<String, Object> meta = new java.util.LinkedHashMap<>();
            meta.put("target", target);
            meta.put("verdict", verdict.isBlank() ? "none" : verdict);
            meta.put("confidence", conf);
            if (!mode.isBlank()) meta.put("inferenceMode", mode);
            if (!summary.isBlank()) meta.put("naturalLanguageSummary", summary);
            if (derivation != null && !derivation.isBlank()) meta.put("derivationTreeJson", derivation);
            putJsonMetadata(meta, "trail", result.path("trail"));
            putJsonMetadata(meta, "evidence", evidence);
            putJsonMetadata(meta, "activatedRules", rules);
            putJsonMetadata(meta, "attributionIndex", result.path("attributionIndex"));
            putJsonMetadata(meta, "traceGaps", result.path("traceGaps"));

            return ToolResult.success("graph_reason: " + target,
                    formatReasonResult(target, verdict, conf, summary, derivation, evidence, rules),
                    meta);

        } catch (Exception e) {
            return ToolResult.error("graph_reason error: " + e.getMessage());
        }
    }

    // package-private — allows direct unit testing of the formatter without a backend
    String formatReasonResult(String target, String verdict, double conf, String summary,
                              String derivationJson, JsonNode evidenceNode, JsonNode rulesNode) {
        StringBuilder sb = new StringBuilder();

        // ── Headline ────────────────────────────────────────────────────────
        if (!verdict.isBlank() && !"null".equalsIgnoreCase(verdict)) {
            sb.append("**").append(verdict).append("**\n");
        }
        sb.append("Target: ").append(target);
        sb.append("\nConfidence: ").append(confidenceToWords(conf))
          .append(" (").append(String.format("%.0f%%", conf * 100)).append(")");

        // ── Plain-English answer ─────────────────────────────────────────────
        if (summary != null && !summary.isBlank()) {
            sb.append("\n\nAnswer:\n").append(summary);
        }

        // ── Supporting evidence (server already humanized atom keys → titles) ──
        if (evidenceNode.isArray() && !evidenceNode.isEmpty()) {
            sb.append("\n\nSupporting evidence:");
            evidenceNode.forEach(e -> sb.append("\n  - ").append(e.asText()));
        }

        // ── Reasoning steps (server already humanized rule strings) ──────────
        if (rulesNode.isArray() && !rulesNode.isEmpty()) {
            sb.append("\n\nReasoning steps:");
            rulesNode.forEach(r -> sb.append("\n  - ").append(r.asText()));
        }

        // ── Detailed derivation trace (included when server produced one) ─────
        if (derivationJson != null && !derivationJson.isBlank()) {
            sb.append("\n\nDetailed trace:\n").append(derivationJson);
        }

        return sb.toString();
    }

    /**
     * Translate a numeric confidence [0,1] into a plain-English tier.
     * Used to avoid surfacing raw probability numbers as the primary signal.
     */
    static String confidenceToWords(double conf) {
        if (conf >= 0.85) return "well-supported";
        if (conf >= 0.65) return "likely";
        if (conf >= 0.40) return "uncertain";
        if (conf >= 0.15) return "weakly supported";
        return "unsupported";
    }

    private String extractError(String body) {
        try {
            JsonNode json = objectMapper.readTree(body);
            String msg = json.path("message").asText(null);
            if (msg != null) return msg;
            msg = json.path("error").asText(null);
            if (msg != null) return msg;
        } catch (Exception ignored) {}
        return body.length() > 200 ? body.substring(0, 200) + "..." : body;
    }

    private void putJsonMetadata(Map<String, Object> metadata, String key, JsonNode value) {
        if (value == null || value.isMissingNode() || value.isNull()) {
            return;
        }
        metadata.put(key, objectMapper.convertValue(value, Object.class));
    }
}
