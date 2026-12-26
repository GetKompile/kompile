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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP tool: {@code crawl_source}
 *
 * <p>Run a single source (local file path, URL, or inline text) through the real unified-crawl
 * pipeline into the project-local knowledge graph, or through
 * {@code POST /api/unified-crawl/single-source} when a remote URL is explicitly configured.
 * Non-preview local calls return a pollable job handle immediately; pass {@code async=false} only
 * for blocking compatibility. Pass {@code dryRun=true} for a synchronous extraction preview with zero persistence.
 * The {@code steps} parameter selects which pipeline stages to execute; dependency resolution
 * ensures required predecessors are always included.</p>
 */
public class CrawlSourceTool implements CliTool {

    private final GroundingBackendClient client;
    private final ObjectMapper objectMapper;
    private LocalProjectCrawlBackend localBackend;

    public CrawlSourceTool(String baseUrl, ObjectMapper objectMapper) {
        this(new GroundingBackendClient(baseUrl), objectMapper);
    }

    /** Visible for testing — lets a {@code MockRestServiceServer} intercept HTTP calls. */
    CrawlSourceTool(GroundingBackendClient client, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.client = client;
    }

    private LocalProjectCrawlBackend localBackend() {
        LocalProjectCrawlBackend backend = this.localBackend;
        if (backend == null) {
            backend = new LocalProjectCrawlBackend(objectMapper);
            this.localBackend = backend;
        }
        return backend;
    }

    @Override
    public String id() { return "crawl_source"; }

    @Override
    public String description() {
        return "Run ONE source through the crawl backend. Without a configured manager, local paths "
                + "and inline text are submitted to an MCP-owned asynchronous job by default; with a manager, paths and URLs "
                + "can run the full distributed pipeline and persist extracted entities and relations. Poll crawl_control "
                + "operation=status with the returned jobId, then call crawl_result when terminal=true. "
                + "Use dryRun=true for a synchronous LLM-extraction preview with ZERO persistence. "
                + "Project-local selectable steps are LOADING, MARKDOWN_EXTRACTION, CHUNKING, "
                + "LEXICAL_INDEX, GRAPH_EXTRACTION, VECTOR_INDEXING, ENTITY_RESOLUTION, "
                + "ENRICHMENT, and LEARNING. Managed backends may advertise additional stages; "
                + "call crawl_discover for the selected backend. Loading, conversion, and chunking "
                + "always run when required. "
                + "Server-side dependency resolution ensures required predecessor stages are always "
                + "included for distributed runs. Default remote wait is 900 s; behind a reverse "
                + "proxy the timeoutSeconds value must stay under the proxy read timeout. "
                + "NOTE: exactly one of path, url, or text must be supplied.";
    }

    @Override
    public String compactHint() {
        return "Crawl one path|url|text. Returns jobId; poll crawl_control status with pollAfterMs, "
                + "then crawl_result. dryRun previews; async=false blocks; steps selects stages.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        props.putObject("path")
                .put("type", "string")
                .put("description", "Absolute or relative filesystem path to the file to crawl.");
        props.putObject("url")
                .put("type", "string")
                .put("description", "URL to crawl (HTTP/HTTPS).");
        props.putObject("text")
                .put("type", "string")
                .put("description", "Inline text content to crawl.");
        props.putObject("title")
                .put("type", "string")
                .put("description", "Optional label / document title for inline text.");
        props.putObject("dryRun")
                .put("type", "boolean")
                .put("default", false)
                .put("description", "true = synchronous extraction preview with zero persistence.");
        props.putObject("async")
                .put("type", "boolean")
                .put("default", true)
                .put("description", "Return immediately with a pollable jobId; use crawl_control status and crawl_result.");
        props.putObject("waitForCompletion")
                .put("type", "boolean")
                .put("default", false)
                .put("description", "Blocking compatibility alias for async=false.");
        ObjectNode stepsNode = props.putObject("steps");
        stepsNode.put("type", "array");
        stepsNode.putObject("items").put("type", "string");
        stepsNode.put("description",
                "Pipeline stages to run. Project-local selectable steps: LOADING, "
                + "MARKDOWN_EXTRACTION, CHUNKING, LEXICAL_INDEX, GRAPH_EXTRACTION, "
                + "VECTOR_INDEXING, ENTITY_RESOLUTION, ENRICHMENT, LEARNING. Managed backends "
                + "may advertise additional stages through crawl_discover. Dependencies are "
                + "resolved by the selected backend. Omit to run all stages.");
        props.putObject("factSheetId")
                .put("type", "integer")
                .put("description", "Optional remote/legacy fact-sheet selector. Omit locally to use the current folder's knowledge base.");
        props.putObject("model")
                .put("type", "string")
                .put("description", "Override the extraction model name.");
        props.putObject("provider").put("type", "string")
                .put("description", "Graph extraction provider: chat, chat:<provider>, or a direct remote provider "
                        + "(e.g. openrouter, xai, zai, custom, gemini-code-assist) selects native text chat with "
                        + "Kompile's existing auth; omit to default to the active configured Kompile chat provider; "
                        + "bare codex/claude remain legacy CLI aliases. Forwarded as graphExtraction.llmProvider locally.");
        props.putObject("pipelineId").put("type", "string")
                .put("description", "Optional document pipeline id (e.g. standard-text, chat-model-document, vlm-document, code).");
        props.putObject("thinking").put("type", "string")
                .put("description", "Optional request-scoped provider-native thinking/effort value for native CHAT_MODEL; omission inherits host chat policy.");
        ObjectNode graphExtraction = props.putObject("graphExtraction");
        graphExtraction.put("type", "object")
                .put("description", "Production graph extraction configuration, as in crawl_documents; provider/model shorthands override llmProvider/modelName.");
        ObjectNode graphProperties = graphExtraction.putObject("properties");
        graphProperties.putObject("llmProvider").put("type", "string");
        graphProperties.putObject("modelName").put("type", "string");
        graphProperties.putObject("thinking").put("type", "string");
        ObjectNode processingRoute = props.putObject("processingRoute");
        processingRoute.put("type", "object")
                .put("description", "Host-local explicit graph backend chain, as in crawl_documents; CHAT_MODEL accepts provider/modelName/thinking, never apiKey/endpointUrl.");
        ObjectNode routeProperties = processingRoute.putObject("properties");
        ObjectNode backends = routeProperties.putObject("backends");
        backends.put("type", "array");
        ObjectNode backend = backends.putObject("items");
        backend.put("type", "object");
        ObjectNode backendProperties = backend.putObject("properties");
        backendProperties.putObject("type").put("type", "string");
        backendProperties.putObject("provider").put("type", "string");
        backendProperties.putObject("modelName").put("type", "string");
        backendProperties.putObject("thinking").put("type", "string");
        props.putObject("deriveOntology")
                .put("type", "boolean")
                .put("description", "Whether to derive ontology types during the crawl (default true). "
                        + "Set false to skip ontology inference and speed up short extraction tasks.");
        props.putObject("timeoutSeconds")
                .put("type", "integer")
                .put("description", "Max seconds to wait for completion (default 900).");
        props.putObject("taskType")
                .put("type", "string")
                .put("description", "Optional eval category / task type (e.g. grounding, structured-data, coding, long-context). "
                        + "When set without explicit provider+model (or when model/provider='auto'), PeerTaskScheduler automatically selects the best available peer and model for extraction.");
        props.putObject("localOnly")
                .put("type", "boolean")
                .put("default", false)
                .put("description", "When using peer-scheduled taskType/auto model selection, restrict to locally hosted models on local or paired peers.");
        props.putObject("autoSchedule")
                .put("type", "boolean")
                .put("default", false)
                .put("description", "Automatically infer crawl task type (coding/structured-data/grounding) and schedule the best peer+model via PeerTaskScheduler.");
        return schema;
    }

    @Override
    public String permissionKey() { return "crawl_source"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.WRITE; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Crawl a source into the knowledge graph");

        // ── Resolve exactly one source (validate before checking availability) ───
        String path   = params.path("path").asText(null);
        String url    = params.path("url").asText(null);
        String text   = params.path("text").asText(null);

        int sourceCount = (path != null && !path.isBlank() ? 1 : 0)
                        + (url  != null && !url.isBlank()  ? 1 : 0)
                        + (text != null && !text.isBlank() ? 1 : 0);
        if (sourceCount == 0) {
            return ToolResult.error("Provide exactly one of: path, url, or text.");
        }
        if (sourceCount > 1) {
            return ToolResult.error("Provide only one of: path, url, or text.");
        }

        // ── Optional peer-based automatic model scheduling for crawl extraction ──
        JsonNode effectiveParams = params;
        String rawProv = params.path("provider").asText(params.path("graphExtraction").path("llmProvider").asText(null));
        String rawMod = params.path("model").asText(params.path("graphExtraction").path("modelName").asText(null));
        var scheduledRoute = ai.kompile.cli.main.sync.PeerTaskRouteResolver.resolveForCrawl(
                context != null ? context.getWorkingDirectory() : null, params, rawProv, rawMod);
        if (scheduledRoute.isPresent() && params.isObject()) {
            var route = scheduledRoute.get();
            ObjectNode copy = ((ObjectNode) params).deepCopy();
            copy.put("provider", route.crawlProvider());
            copy.put("model", route.crawlModel());
            copy.remove("taskType");
            copy.remove("task_type");
            copy.remove("localOnly");
            copy.remove("local_only");
            copy.remove("autoSchedule");
            effectiveParams = copy;
        }

        boolean localOnlyRequested = (InstalledCliExtensions.isLocalRuntimePresent()
                && LocalProjectGraphBackend.usesNativeChat(effectiveParams))
                || effectiveParams.hasNonNull("graphExtraction")
                || effectiveParams.hasNonNull("processingRoute");
        if (localOnlyRequested || !client.isAvailable()) {
            if (!InstalledCliExtensions.isLocalRuntimePresent()) {
                return ToolResult.error(OptionalToolAvailability.unavailableOrDefault(id()));
            }
            return localBackend().crawlSource(effectiveParams, context);
        }

        // ── Timeout ───────────────────────────────────────────────────────
        int timeoutSeconds = effectiveParams.path("timeoutSeconds").asInt(0);
        if (timeoutSeconds <= 0) {
            timeoutSeconds = 900;
        }

        // ── Build request body ────────────────────────────────────────────
        try {
            ObjectNode body = objectMapper.createObjectNode();

            if (path != null && !path.isBlank()) {
                body.put("pathOrUrl", path);
            } else if (url != null && !url.isBlank()) {
                body.put("pathOrUrl", url);
            } else {
                // text / inline content
                body.put("content", text);
                String title = effectiveParams.path("title").asText(null);
                if (title != null && !title.isBlank()) {
                    body.put("label", title);
                }
            }

            boolean dryRun = effectiveParams.path("dryRun").asBoolean(false);
            body.put("dryRun", dryRun);
            body.put("waitTimeoutSeconds", timeoutSeconds);

            // Optional steps array
            JsonNode stepsNode = effectiveParams.path("steps");
            if (stepsNode.isArray() && stepsNode.size() > 0) {
                ArrayNode stepsArr = body.putArray("steps");
                stepsNode.forEach(s -> stepsArr.add(s.asText()));
            }

            // Optional factSheetId
            JsonNode fsNode = effectiveParams.path("factSheetId");
            if (!fsNode.isMissingNode() && !fsNode.isNull()) {
                body.put("factSheetId", fsNode.asLong());
            }

            // Optional model override (includes peer-scheduled route if resolved)
            String model = effectiveParams.path("model").asText(null);
            if (model != null && !model.isBlank()) {
                body.put("modelName", model);
            }
            String provider = effectiveParams.path("provider").asText(null);
            if (provider != null && !provider.isBlank()) {
                body.put("llmProvider", provider);
            }

            // Optional deriveOntology (default true — omit to let server use its default)
            JsonNode deriveOntologyNode = params.path("deriveOntology");
            if (!deriveOntologyNode.isMissingNode() && !deriveOntologyNode.isNull()) {
                body.put("deriveOntology", deriveOntologyNode.asBoolean(true));
            }

            String jsonBody = objectMapper.writeValueAsString(body);

            // Use timeoutSeconds + 30s buffer for the HTTP read timeout
            Duration readTimeout = Duration.ofSeconds(timeoutSeconds + 30L);
            GroundingBackendClient.GroundingResponse resp =
                    client.post("/api/unified-crawl/single-source", jsonBody, readTimeout);

            // ── Error handling ────────────────────────────────────────────
            if (resp.statusCode() == 503) {
                return ToolResult.error("crawl_source: backend busy or unavailable (HTTP 503): "
                        + extractError(resp.body()));
            }
            if (resp.statusCode() != 200) {
                return ToolResult.error("crawl_source failed (HTTP " + resp.statusCode() + "): "
                        + extractError(resp.body()));
            }

            // ── Parse 200 response ────────────────────────────────────────
            JsonNode r = objectMapper.readTree(resp.body());

            boolean isDryRun   = r.path("dryRun").asBoolean(false);
            boolean completed  = r.path("completed").asBoolean(false);
            boolean persisted  = r.path("persisted").asBoolean(false);
            String  status     = r.path("status").asText("");
            String  jobId      = r.path("jobId").asText(null);
            long    fsId       = r.path("factSheetId").asLong(0);
            int     entityCount   = r.path("entityCount").asInt(0);
            int     relationCount = r.path("relationCount").asInt(0);
            int     chunksCreated = r.path("chunksCreated").asInt(0);
            int     docsLoaded    = r.path("documentsLoaded").asInt(0);
            int     errorCount    = r.path("errorCount").asInt(0);

            StringBuilder sb = new StringBuilder();

            // ── Status headline ───────────────────────────────────────────
            if (isDryRun) {
                sb.append("Dry-run complete (no data persisted).");
            } else if (persisted && completed) {
                sb.append("Crawl complete. persisted=true, status=").append(status).append(".");
            } else if (!completed && jobId != null && !jobId.isBlank()) {
                sb.append("Crawl still running as job ").append(jobId)
                  .append(" — poll GET /api/unified-crawl/jobs/").append(jobId).append(".");
            } else {
                sb.append("Crawl status=").append(status).append(".");
            }
            sb.append("\n");

            // ── Source line ───────────────────────────────────────────────
            if (path != null && !path.isBlank()) {
                sb.append("Source: ").append(path).append("\n");
            } else if (url != null && !url.isBlank()) {
                sb.append("Source: ").append(url).append("\n");
            } else {
                sb.append("Source: [inline text]\n");
            }

            // ── Counts ────────────────────────────────────────────────────
            sb.append("Entities: ").append(entityCount)
              .append("  Relations: ").append(relationCount)
              .append("  Chunks: ").append(chunksCreated)
              .append("  Documents: ").append(docsLoaded).append("\n");

            // ── Fact sheet ────────────────────────────────────────────────
            if (fsId != 0) {
                sb.append("Fact sheet: ").append(fsId).append("\n");
            }

            // ── Ontology derived flag (if present in response) ────────────
            JsonNode ontologyDerivedNode = r.path("ontologyDerived");
            if (!ontologyDerivedNode.isMissingNode()) {
                sb.append("Ontology derived: ").append(ontologyDerivedNode.asBoolean()).append("\n");
            }

            // ── Warnings (first few) ──────────────────────────────────────
            JsonNode warningsNode = r.path("warnings");
            if (warningsNode.isArray() && warningsNode.size() > 0) {
                int shown = Math.min(warningsNode.size(), 3);
                sb.append("Warnings (").append(warningsNode.size()).append("):");
                for (int i = 0; i < shown; i++) {
                    sb.append("\n  ").append(warningsNode.get(i).asText());
                }
                if (warningsNode.size() > shown) {
                    sb.append("\n  ... and ").append(warningsNode.size() - shown).append(" more.");
                }
                sb.append("\n");
            }

            // ── Error count ───────────────────────────────────────────────
            if (errorCount > 0) {
                sb.append("Errors: ").append(errorCount).append("\n");
            }

            // ── Per-step summary ──────────────────────────────────────────
            JsonNode stepsPlannedNode = r.path("stepsPlanned");
            JsonNode stepsResultNode  = r.path("steps");
            if (!stepsPlannedNode.isMissingNode() && stepsPlannedNode.isObject()
                    && stepsPlannedNode.size() > 0) {
                // Build a lookup from stepId → steps[] snapshot
                Map<String, JsonNode> stepSnapshots = new LinkedHashMap<>();
                if (stepsResultNode.isArray()) {
                    stepsResultNode.forEach(s -> {
                        String sid = s.path("stepId").asText(null);
                        if (sid != null) stepSnapshots.put(sid, s);
                    });
                }

                List<String> stepParts = new ArrayList<>();
                Iterator<Map.Entry<String, JsonNode>> it = stepsPlannedNode.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> entry = it.next();
                    String stepId   = entry.getKey();
                    String decision = entry.getValue().asText("");
                    if ("SKIP".equals(decision)) {
                        stepParts.add(stepId + " skipped");
                    } else {
                        JsonNode snap = stepSnapshots.get(stepId);
                        if (snap != null) {
                            String stepStatus = snap.path("status").asText("");
                            long elapsedMs    = snap.path("elapsedMs").asLong(0);
                            String elapsedStr = elapsedMs > 0
                                    ? String.format("%.1fs", elapsedMs / 1000.0) : "?";
                            stepParts.add(stepId + " ✓ " + elapsedStr
                                    + (stepStatus.isBlank() ? "" : " [" + stepStatus + "]"));
                        } else {
                            stepParts.add(stepId + " " + decision);
                        }
                    }
                }
                if (!stepParts.isEmpty()) {
                    sb.append("Steps: ").append(String.join(" · ", stepParts)).append("\n");
                }
            }

            // ── Metadata map ──────────────────────────────────────────────
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("entityCount",    entityCount);
            metadata.put("relationCount",  relationCount);
            metadata.put("chunksCreated",  chunksCreated);
            metadata.put("documentsLoaded", docsLoaded);
            metadata.put("persisted",  persisted);
            metadata.put("completed",  completed);
            metadata.put("status",     status);
            if (jobId != null && !jobId.isBlank()) {
                metadata.put("jobId", jobId);
            }
            if (fsId != 0) {
                metadata.put("factSheetId", fsId);
            }
            if (!stepsPlannedNode.isMissingNode() && stepsPlannedNode.isObject()
                    && stepsPlannedNode.size() > 0) {
                Map<String, String> spMap = new LinkedHashMap<>();
                stepsPlannedNode.fields().forEachRemaining(e -> spMap.put(e.getKey(), e.getValue().asText()));
                metadata.put("stepsPlanned", spMap);
            }
            if (!isDryRun && (persisted || jobId != null)) {
                CrawlResultHandle.from(r, "managed", jobId, null).attachTo(metadata);
            }

            String sourceLabel = (path != null && !path.isBlank()) ? path
                               : (url  != null && !url.isBlank())  ? url
                               : "[inline text]";
            return ToolResult.success("crawl_source: " + sourceLabel,
                    sb.toString().trim(), metadata);

        } catch (GroundingBackendClient.TransportException e) {
            if (InstalledCliExtensions.isLocalRuntimePresent()) {
                return localBackend().crawlSource(params, context);
            }
            return ToolResult.error("crawl_source could not reach configured crawl server: " + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("crawl_source error: " + e.getMessage());
        }
    }

    private String extractError(String body) {
        try {
            JsonNode json = objectMapper.readTree(body);
            String msg = json.path("message").asText(null);
            if (msg != null) return msg;
            msg = json.path("error").asText(null);
            if (msg != null) return msg;
        } catch (Exception ignored) {
        }
        return body.length() > 200 ? body.substring(0, 200) + "..." : body;
    }
}
