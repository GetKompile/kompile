/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.contextualintelligence;

import ai.kompile.cli.common.interop.mcp.HarnessMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Spring service adapter over the shared {@link HarnessMcpClient} ({@code kompile-cli-common}),
 * exposing typed crawl and integration helpers for Contextual Intelligence ({@code :8083}).
 */
@Service
public class HarnessMcpCrawlBridge {

    static final Duration DEFAULT_DISCOVER_TIMEOUT = Duration.ofSeconds(45);
    static final Duration DEFAULT_CRAWL_TIMEOUT = Duration.ofSeconds(90);
    static final Duration DEFAULT_CONTROL_TIMEOUT = Duration.ofSeconds(45);

    @FunctionalInterface
    public interface ToolInvoker {
        McpToolResponse invoke(Path workDir, String toolName, Map<String, Object> arguments, Duration timeout)
                throws IOException;
    }

    public record McpToolResponse(
            boolean ok,
            JsonNode data,
            String rawText,
            String error
    ) {
        public static McpToolResponse success(JsonNode data, String rawText) {
            return new McpToolResponse(true, data, rawText, null);
        }

        public static McpToolResponse failure(String error, String rawText) {
            return new McpToolResponse(false, null, rawText, error);
        }

        static McpToolResponse fromClient(HarnessMcpClient.McpToolResponse res) {
            if (res == null) {
                return failure("Null MCP response", null);
            }
            return res.ok()
                    ? success(res.data(), res.rawText())
                    : failure(res.error(), res.rawText());
        }

        HarnessMcpClient.McpToolResponse toClient() {
            return ok
                    ? HarnessMcpClient.McpToolResponse.success(data, rawText)
                    : HarnessMcpClient.McpToolResponse.failure(error, rawText);
        }
    }

    private final HarnessMcpClient client;

    @Autowired
    public HarnessMcpCrawlBridge(ObjectMapper objectMapper) {
        this.client = new HarnessMcpClient(objectMapper, "kompile-contextual-intelligence");
    }

    /** Package-private constructor for unit tests injecting a deterministic tool invoker. */
    HarnessMcpCrawlBridge(ObjectMapper objectMapper, ToolInvoker invoker, Path resolvedBinary) {
        HarnessMcpClient.ToolInvoker adapted = invoker == null
                ? null
                : (workDir, toolName, arguments, timeout) -> invoker.invoke(workDir, toolName, arguments, timeout).toClient();
        this.client = new HarnessMcpClient(objectMapper, adapted, resolvedBinary);
    }

    public boolean isHarnessAvailable() {
        return client.isHarnessAvailable();
    }

    public String getHarnessBinaryPath() {
        return client.getHarnessBinaryPath();
    }

    public String getResolvedBinaryPath() {
        return client.getHarnessBinaryPath();
    }

    public boolean hasActiveSession(Path workDir) {
        return client.hasActiveSession(workDir);
    }

    public McpToolResponse discover(Path workDir, String section) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("section", section == null || section.isBlank() ? "all" : section);
        return callTool(workDir, "crawl_discover", args, DEFAULT_DISCOVER_TIMEOUT);
    }

    public McpToolResponse crawlDocuments(Path workDir, Map<String, Object> args) throws IOException {
        return callTool(workDir, "crawl_documents", args, DEFAULT_CRAWL_TIMEOUT);
    }

    public McpToolResponse crawlSource(Path workDir, Map<String, Object> args) throws IOException {
        return callTool(workDir, "crawl_source", args, DEFAULT_CRAWL_TIMEOUT);
    }

    public McpToolResponse crawlControl(Path workDir, String operation, String jobId) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("operation", operation);
        if (jobId != null && !jobId.isBlank()) {
            args.put("jobId", jobId);
        }
        return callTool(workDir, "crawl_control", args, DEFAULT_CONTROL_TIMEOUT);
    }

    public McpToolResponse crawlResult(Path workDir, String jobId) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("jobId", jobId);
        return callTool(workDir, "crawl_result", args, DEFAULT_CONTROL_TIMEOUT);
    }

    public McpToolResponse integrationsStatus(Path workDir) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("action", "status");
        return callTool(workDir, "integrations", args, DEFAULT_DISCOVER_TIMEOUT);
    }

    public McpToolResponse integrationsGuide(Path workDir, String provider) throws IOException {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("action", "oauth_guide");
        args.put("provider", provider);
        return callTool(workDir, "integrations", args, DEFAULT_DISCOVER_TIMEOUT);
    }

    public McpToolResponse callTool(Path workDir, String toolName, Map<String, Object> arguments, Duration timeout)
            throws IOException {
        return McpToolResponse.fromClient(client.callTool(workDir, toolName, arguments, timeout));
    }

    @PreDestroy
    public void shutdown() {
        client.close();
    }

    /** Delegates to {@link HarnessMcpClient#extractPayload(JsonNode, String, ObjectMapper)}. */
    static JsonNode extractPayload(JsonNode result, String rawText, ObjectMapper mapper) {
        return HarnessMcpClient.extractPayload(result, rawText, mapper);
    }

    static Path resolveKompileBinary() {
        return HarnessMcpClient.resolveKompileBinary();
    }
}
