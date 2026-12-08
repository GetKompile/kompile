/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.models.HuggingFaceModelLibrary;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * MCP tool exposing local model inventory and HuggingFace model discovery/inspection/download
 * backed by {@link HuggingFaceModelLibrary}.
 */
public final class ModelLibraryTool implements CliTool {
    private static final Set<String> ACTIONS = Set.of("status", "list", "search", "inspect", "download", "remove");

    private final ObjectMapper mapper;
    private final Supplier<HuggingFaceModelLibrary> librarySupplier;

    public ModelLibraryTool(ObjectMapper mapper) {
        this(mapper, HuggingFaceModelLibrary::new);
    }

    ModelLibraryTool(ObjectMapper mapper, Supplier<HuggingFaceModelLibrary> librarySupplier) {
        this.mapper = mapper;
        this.librarySupplier = librarySupplier;
    }

    @Override
    public String id() {
        return "model_library";
    }

    @Override
    public String description() {
        return "Discover, inspect, list, download, and manage local/HuggingFace model artifacts in Kompile's "
                + "shared model library cache (status, list, search, inspect, download, remove).";
    }

    @Override
    public String compactHint() {
        return "action=status|list|search|inspect|download|remove; browse local model cache and HuggingFace catalog";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string")
                .put("description", "Library action: status, list, search, inspect, download, or remove.")
                .putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);
        props.putObject("query").put("type", "string")
                .put("description", "search: search query string for HuggingFace models.");
        props.putObject("tag").put("type", "string")
                .put("description", "search: optional HuggingFace pipeline/task tag filter (e.g. image-text-to-text, gguf).");
        props.putObject("limit").put("type", "integer").put("minimum", 1).put("maximum", 50).put("default", 15);
        props.putObject("repoId").put("type", "string")
                .put("description", "inspect/download: HuggingFace repository id (e.g. org/model-name).");
        props.putObject("filename").put("type", "string")
                .put("description", "download: optional specific file to download from the repository.");
        props.putObject("modelId").put("type", "string")
                .put("description", "download/remove: local model identifier in Kompile's model cache.");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "model_library";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown model_library action: " + action
                    + ". Expected one of: status, list, search, inspect, download, remove.");
        }
        if ("download".equals(action) || "remove".equals(action)) {
            context.checkPermission(permissionKey(), "Modify local model library cache");
        }
        try {
            HuggingFaceModelLibrary library = librarySupplier.get();
            ObjectNode result = switch (action) {
                case "status" -> library.status();
                case "list" -> library.listLocal();
                case "search" -> library.search(
                        optionalText(params, "query"),
                        optionalText(params, "tag"),
                        params.path("limit").asInt(15));
                case "inspect" -> library.inspectRepo(requiredText(params, "repoId"));
                case "download" -> library.download(
                        requiredText(params, "repoId"),
                        optionalText(params, "filename"),
                        optionalText(params, "modelId"));
                case "remove" -> library.removeCached(requiredText(params, "modelId"));
                default -> throw new IllegalStateException("Unhandled action: " + action);
            };
            return ToolResult.success("model_library " + action,
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result),
                    Map.of("action", action));
        } catch (Exception failure) {
            return ToolResult.error("model_library " + action + " failed: " + failure.getMessage());
        }
    }

    private static String requiredText(JsonNode params, String field) {
        String value = optionalText(params, field);
        if (value == null) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String optionalText(JsonNode params, String field) {
        String value = params.path(field).asText(null);
        return value == null || value.isBlank() ? null : value.strip();
    }
}
