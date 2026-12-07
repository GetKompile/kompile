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
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * MCP tool: {@code graph_extraction}
 *
 * <p>Controls entity and relationship extraction configuration, domain schema presets,
 * extraction model/fallback policies, and direct multi-agent extraction against a running
 * Contextual Intelligence or Kompile server ({@code /api/graph-extraction/*},
 * {@code /api/graph/extraction-models}, {@code /api/graph/multi-agent/*}).</p>
 */
public class GraphExtractionTool implements CliTool {

    private final GroundingBackendClient client;
    private final ObjectMapper objectMapper;

    public GraphExtractionTool(String baseUrl, ObjectMapper objectMapper) {
        this(new GroundingBackendClient(baseUrl), objectMapper);
    }

    GraphExtractionTool(GroundingBackendClient client, ObjectMapper objectMapper) {
        this.client = client;
        this.objectMapper = objectMapper;
    }

    @Override
    public String id() { return "graph_extraction"; }

    @Override
    public String compactHint() {
        return "Control entity/graph extraction & schema presets on Contextual Intelligence: "
                + "action=status|get_config|update_config|reset_config|schema_modes|list_presets|apply_preset|"
                + "list_models|get_fallback|update_fallback|extract|extract_and_persist.";
    }

    @Override
    public String description() {
        return "Inspect and control entity/relationship extraction on a Contextual Intelligence or Kompile server. "
                + "Actions: status, get_config, update_config (with config object), reset_config, schema_modes, "
                + "list_presets, apply_preset (presetId), list_models, get_fallback, update_fallback (fallback object), "
                + "extract (preview multi-agent extraction on text), extract_and_persist (extract and save to graph).";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("action")
                .put("type", "string")
                .put("default", "status")
                .put("description", "Action: status, get_config, update_config, reset_config, schema_modes, "
                        + "list_presets, apply_preset, list_models, get_fallback, update_fallback, extract, extract_and_persist.");
        props.putObject("presetId")
                .put("type", "string")
                .put("description", "Schema preset ID for action=apply_preset.");
        props.putObject("config")
                .put("type", "object")
                .put("description", "Partial GraphExtractionConfig payload for action=update_config.");
        props.putObject("fallback")
                .put("type", "object")
                .put("description", "FallbackConfig payload for action=update_fallback (fallbackEnabled, fallbackOnTimeouts, extractionTimeoutSeconds, providerOrder).");
        props.putObject("text")
                .put("type", "string")
                .put("description", "Source text for action=extract or action=extract_and_persist.");
        props.putObject("strategy")
                .put("type", "string")
                .put("description", "Optional multi-agent strategy name for action=extract / extract_and_persist.");
        props.putObject("factSheetId")
                .put("type", "integer")
                .put("description", "Optional fact sheet ID for action=extract_and_persist.");
        return schema;
    }

    @Override
    public String permissionKey() { return "graph_extraction"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.WRITE; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Manage graph extraction");
        if (!client.isAvailable()) {
            return ToolResult.error(OptionalToolAvailability.unavailableOrDefault(id()));
        }

        String action = params.path("action").asText("status").trim().toLowerCase(Locale.ROOT);
        try {
            GroundingBackendClient.GroundingResponse resp = switch (action) {
                case "status" -> client.get("/api/graph-extraction/status");
                case "get_config" -> client.get("/api/graph-extraction/config");
                case "update_config" -> {
                    JsonNode cfg = params.has("config") ? params.get("config") : params;
                    yield client.put("/api/graph-extraction/config", objectMapper.writeValueAsString(cfg));
                }
                case "reset_config" -> client.post("/api/graph-extraction/config/reset", "{}");
                case "schema_modes" -> client.get("/api/graph-extraction/schema-modes");
                case "list_presets" -> client.get("/api/graph-extraction/schema-presets");
                case "apply_preset" -> {
                    String presetId = params.path("presetId").asText("").trim();
                    if (presetId.isBlank()) {
                        yield null;
                    }
                    yield client.post("/api/graph-extraction/schema-presets/"
                            + URLEncoder.encode(presetId, StandardCharsets.UTF_8) + "/apply", "{}");
                }
                case "list_models" -> client.get("/api/graph/extraction-models");
                case "get_fallback" -> client.get("/api/graph-extraction/fallback-config");
                case "update_fallback" -> {
                    JsonNode fb = params.has("fallback") ? params.get("fallback") : params;
                    yield client.put("/api/graph-extraction/fallback-config", objectMapper.writeValueAsString(fb));
                }
                case "extract", "extract_and_persist" -> {
                    String text = params.path("text").asText("");
                    if (text.isBlank()) {
                        yield null;
                    }
                    ObjectNode req = objectMapper.createObjectNode();
                    req.put("text", text);
                    if (!params.path("strategy").asText("").isBlank()) {
                        req.put("strategy", params.path("strategy").asText());
                    }
                    if (!params.path("factSheetId").isMissingNode() && !params.path("factSheetId").isNull()) {
                        req.set("factSheetId", params.get("factSheetId"));
                    }
                    String path = "extract_and_persist".equals(action)
                            ? "/api/graph/multi-agent/extract-and-persist"
                            : "/api/graph/multi-agent/extract";
                    yield client.post(path, objectMapper.writeValueAsString(req), Duration.ofSeconds(120));
                }
                default -> throw new IllegalArgumentException("Unsupported graph_extraction action: " + action);
            };

            if (resp == null) {
                return ToolResult.error("graph_extraction action '" + action + "' is missing required parameters.");
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return ToolResult.error("graph_extraction (" + action + ") failed (HTTP " + resp.statusCode() + "): "
                        + resp.body());
            }

            JsonNode parsed = objectMapper.readTree(resp.body());
            return ToolResult.success("graph_extraction: " + action,
                    objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(parsed),
                    Map.of("action", action));
        } catch (Exception e) {
            return ToolResult.error("graph_extraction error: " + e.getMessage());
        }
    }
}
