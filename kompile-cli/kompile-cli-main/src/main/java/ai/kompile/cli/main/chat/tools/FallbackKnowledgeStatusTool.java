/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lightweight fallback {@code knowledge_status} tool exposed when {@code builtin.knowledge}
 * is absent (for example in a stripped remote-only CLI harness with no local runtime and no
 * remote server). Ensures users and MCP clients receive an explicit, structured readiness
 * report with exact install/connect guidance rather than a missing tool.
 */
public final class FallbackKnowledgeStatusTool implements CliTool {

    private final String baseUrl;

    public FallbackKnowledgeStatusTool(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    @Override
    public String id() {
        return "knowledge_status";
    }

    @Override
    public String description() {
        return "Report knowledge/RAG/embeddings runtime availability for this CLI session.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        schema.putObject("properties");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "knowledge";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.READ_ONLY;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) {
        boolean hasServer = baseUrl != null && !baseUrl.isBlank();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("localRuntimeInstalled", false);
        meta.put("remoteServerConnected", hasServer);
        meta.put("denseEmbeddingsAvailable", false);
        meta.put("semanticMemoryMode", "tfidf-only");
        meta.put("installCommand", OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT);
        if (hasServer) {
            meta.put("serverUrl", baseUrl);
        }
        String text = "Knowledge/RAG local runtime is not active in this CLI harness.\n"
                + "  localRuntimeInstalled: false\n"
                + "  remoteServerConnected: " + hasServer + (hasServer ? " (" + baseUrl + ")" : "") + "\n"
                + "  semanticMemoryMode: tfidf-only (dense embeddings require local-runtime)\n"
                + "  enableLocal: " + OptionalToolAvailability.LOCAL_RUNTIME_INSTALL_HINT + "\n"
                + "  enableRemote: pass --url <kompile-server-url>";
        return ToolResult.success("knowledge_status", text, meta);
    }
}
