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
import ai.kompile.cli.main.chat.tools.KompileBackendClient;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.OfflineToolRuntime;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.ConnectException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP tool: {@code ask_graph_explain_fused}
 *
 * <p>Runs ALL applicable reasoning engines concurrently (GROUNDING, HYBRID, PSL, MEBN,
 * CAUSAL, and Graph-RAG) for a given target and returns a single merged evidence trace
 * showing how each modality contributed to the fused answer.</p>
 *
 * <p>Calls {@code POST /api/explain/fused} which is backed by
 * {@code FusedReasonerService.explainAll()} in kompile-app-main.</p>
 */
public class AskGraphFusedTool implements CliTool {

    private final KompileBackendClient backend;
    private final ObjectMapper objectMapper;
    private final boolean remoteConfigured;

    public AskGraphFusedTool(String baseUrl, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.backend = KompileBackendClient.getInstance();
        this.remoteConfigured = baseUrl != null && !baseUrl.isBlank();
        if (remoteConfigured) {
            backend.setBaseUrl(baseUrl);
        }
    }

    @Override
    public String id() { return "ask_graph_explain_fused"; }

    @Override
    public String description() {
        return "Explain a target by fusing multi-modal graph evidence (5-channel dossier, QBAF argumentation, "
                + "Belnap inconsistency detection, and Subjective Logic / PCR5 high-conflict fusion locally; "
                + "all server engines in managed mode). Optional chatModel.provider/modelId adds host-native "
                + "interpretation, clearly separate from engine results.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        GraphChatSupport.addSchema(props);

        props.putObject("target")
                .put("type", "string")
                .put("description", "The atom key, entity id, or natural-language question to explain. "
                        + "Available evidence modalities depend on the configured graph backend.");
        props.putObject("factSheetId")
                .put("type", "integer")
                .put("description", "Optional remote/legacy graph selector; omit locally to use the current folder's knowledge base.");
        props.putObject("depth")
                .put("type", "integer")
                .put("description", "Derivation depth cap for the grounding engine. Default: 3.")
                .put("default", 3);
        props.putObject("preserve_uncertainty")
                .put("type", "boolean")
                .put("description", "When true, preserve calibrated uncertainty and cross-modality dispersion instead of hard-rounding borderline fused scores. Default: false.")
                .put("default", false);
        props.putObject("audit_rules")
                .put("type", "boolean")
                .put("description", "When true on project-local graphs, run LLM-free RuleBookAD-style structural/cardinality/type anomaly auditing with single-sentence explanations. Default: false.")
                .put("default", false);
        props.putObject("sessionId")
                .put("type", "string")
                .put("description", "Optional session id for audit correlation.");

        schema.putArray("required").add("target");
        return schema;
    }

    @Override
    public String permissionKey() { return "ask_graph_explain_fused"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.READ_ONLY; }

    @Override
    public String compactHint() {
        return "Fused multi-modal explanation for an atom, entity, or question (local QBAF + PCR5/SL fusion "
                + "and Belnap conflict check; server fuses all backend engines).";
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Fused multi-modal explain");
        return GraphChatSupport.execute(id(), params, context, objectMapper, p -> executeGraph(p, context));
    }

    private ToolResult executeGraph(JsonNode params, ToolContext context) throws ToolExecutionException {
        String target = params.path("target").asText("");
        if (target.isBlank()) {
            return ToolResult.error("target is required");
        }

        if (!remoteConfigured) {
            return OfflineToolRuntime.execute(id(), params, context, objectMapper);
        }
        if (!backend.isAvailable()) {
            return ToolResult.error("The explicitly configured remote fused explanation service is unavailable at "
                    + backend.baseUrlFor("/api/explain/fused")
                    + ". Remove --url to use the in-process graph.");
        }

        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("target", target);
            if (!params.path("factSheetId").isMissingNode()) body.set("factSheetId", params.get("factSheetId"));
            if (!params.path("depth").isMissingNode())       body.set("depth", params.get("depth"));
            if (!params.path("sessionId").isMissingNode())   body.set("sessionId", params.get("sessionId"));

            var resp = backend.post("/api/explain/fused",
                    objectMapper.writeValueAsString(body), Duration.ofSeconds(60));

            if (resp.statusCode() == 503) {
                return ToolResult.error("ask_graph_explain_fused: fused service unavailable on the server.");
            }
            if (resp.statusCode() != 200) {
                return ToolResult.error("ask_graph_explain_fused failed (HTTP " + resp.statusCode() + "): "
                        + extractError(resp.body()));
            }

            JsonNode result = objectMapper.readTree(resp.body());
            double fusedConf = result.path("fusedConfidence").asDouble(0.0);
            int modalityCount = result.path("modalityCount").asInt(0);
            long activeCount = result.path("activeModalityCount").asLong(0);
            String nlAnswer = result.path("naturalLanguageAnswer").asText("");
            JsonNode summaries = result.path("summaries");
            JsonNode trail = result.path("trail");

            StringBuilder sb = new StringBuilder();
            sb.append("**Fused multi-modal explain** — ").append(target);
            sb.append("\nFused confidence: ").append(String.format("%.3f", fusedConf));
            sb.append("\nModalities ran: ").append(modalityCount)
              .append(" (").append(activeCount).append(" active)");

            if (!nlAnswer.isBlank()) {
                sb.append("\n\n**Synthesised answer:**\n").append(nlAnswer);
            }

            if (summaries.isArray() && summaries.size() > 0) {
                sb.append("\n\n**Per-modality evidence:**");
                JsonNode modalities = trail.path("modalities");
                for (int i = 0; i < summaries.size(); i++) {
                    String summary = summaries.get(i).asText();
                    String kind = modalities.isArray() && i < modalities.size()
                            ? modalities.get(i).path("kind").asText("")
                            : "";
                    sb.append("\n  [").append(kind).append("] ").append(summary);

                    // Show up to 3 detail lines per modality
                    JsonNode details = modalities.isArray() && i < modalities.size()
                            ? modalities.get(i).path("details") : null;
                    if (details != null && details.isArray()) {
                        int shown = 0;
                        for (JsonNode d : details) {
                            if (shown++ >= 3) { sb.append("\n    ..."); break; }
                            sb.append("\n    - ").append(d.asText());
                        }
                    }
                }
            }

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("target", target);
            metadata.put("fusedConfidence", fusedConf);
            metadata.put("modalityCount", modalityCount);
            metadata.put("activeModalityCount", activeCount);
            if (!nlAnswer.isBlank()) metadata.put("naturalLanguageAnswer", nlAnswer);
            putJsonMetadata(metadata, "trail", trail);

            if (params.path("preserve_uncertainty").asBoolean(false)) {
                java.util.List<Double> modalityScores = new java.util.ArrayList<>();
                JsonNode modalitiesNode = trail.path("modalities");
                if (modalitiesNode.isArray()) {
                    for (JsonNode m : modalitiesNode) {
                        if (m.has("confidence")) modalityScores.add(m.path("confidence").asDouble());
                        else if (m.has("score")) modalityScores.add(m.path("score").asDouble());
                    }
                }
                GraphRuleBookAuditor.UncertaintySummary uncertaintySummary =
                        GraphRuleBookAuditor.assessFused(fusedConf, modalityScores, 0.5);
                sb.append(uncertaintySummary.formatBlock());
                metadata.put("uncertaintyPreservation", uncertaintySummary.toMap());
            }

            return ToolResult.success("ask_graph_explain_fused: " + target, sb.toString(), metadata);

        } catch (ConnectException e) {
            return ToolResult.error("The explicitly configured remote fused-reasoning service became unavailable. "
                    + "Remove --url to continue with in-process reasoning. " + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("ask_graph_explain_fused error: " + e.getMessage());
        }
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
        if (value == null || value.isMissingNode() || value.isNull()) return;
        metadata.put(key, objectMapper.convertValue(value, Object.class));
    }
}
