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
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * MCP tool: {@code graph_psl}
 *
 * <p>Executes bounded Java ADMM MAP inference on the canonical portable PSL program
 * ({@code reasoning/fol-psl-program.v1.json}) archived in the local {@code .kgraph} bundle,
 * matching the {@code kompile-graph-reasoning-local} {@code graph_psl} contract.</p>
 */
public class GraphPslTool implements CliTool {

    private final ObjectMapper objectMapper;

    public GraphPslTool(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String id() { return "graph_psl"; }

    @Override
    public String compactHint() {
        return "Run bounded Java ADMM inference on the archived portable PSL program (fol-psl-program.v1.json). "
                + "Optional evidence={targetAtom: truthIn01}, maxIterations<=2000.";
    }

    @Override
    public String description() {
        return "Run bounded Java ADMM inference over the canonical portable PSL/HL-MRF program "
                + "(reasoning/fol-psl-program.v1.json) stored in the knowledge graph. "
                + "Returns soft-truth predicate assignments, convergence status, and hard-constraint residuals. "
                + "Optional evidence fixes archived target atom values in [0,1] for counterfactual soft-logic queries. "
                + "If the program is missing or stale, run knowledge_graph action=learn first.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("maxIterations")
                .put("type", "integer")
                .put("minimum", 1)
                .put("maximum", 2000)
                .put("default", 2000)
                .put("description", "ADMM iteration cap (default 2000).");
        props.putObject("evidence")
                .put("type", "object")
                .put("description", "Optional map of archived target atom keys to soft truth values in [0,1].");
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
        context.checkPermission(permissionKey(), "Run portable PSL inference");
        return OfflineToolRuntime.execute(id(), params, context, objectMapper);
    }
}
