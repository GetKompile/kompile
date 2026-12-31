package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelRouteCatalog;
import ai.kompile.cli.main.chat.config.ModelRouting;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.McpToolAnnotations;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Route discovery shared by direct chat, stdio MCP, and daemon MCP. Never runs a model turn. */
public class ResolveModelTool implements CliTool {
    private final ObjectMapper mapper;
    private final Path workDir;
    private final Supplier<ChatConfig> configuration;

    public ResolveModelTool(ObjectMapper mapper, Path workDir) {
        this(mapper, workDir, () -> {
            ChatConfig session = ChatConfig.loadParentSession();
            return session != null ? session : ChatConfig.loadOrFromEnv(workDir);
        });
    }

    public ResolveModelTool(ObjectMapper mapper, Path workDir, Supplier<ChatConfig> configuration) {
        this.mapper = mapper == null ? JsonUtils.standardMapper() : mapper;
        this.workDir = workDir;
        this.configuration = configuration;
    }

    public String id() { return "resolve_model"; }
    public String permissionKey() { return "read"; }
    public McpToolAnnotations mcpAnnotations() { return new McpToolAnnotations(true, false, true, true); }

    public String description() {
        return "Search Kompile providers, auth routes and models before dispatch. "
                + "action=providers lists registered providers (registration is not proof of valid credentials); "
                + "families shows model-family routing; models requires provider and accepts query. "
                + "authentication_method: " + ChatConfig.ANTHROPIC_AUTH_ROUTES + ". "
                + "Copy taskArguments from a model result. MCP task also needs agent=kompile; direct chat uses role/agent_type. "
                + "Vendor Agent tools are not Kompile dispatch. No model invocation, login, or account fallback occurs here.";
    }

    public String compactHint() {
        return "Search routes: action=providers|families|models, provider, authentication_method=oauth|api-key, query. Copy taskArguments; MCP task needs agent=kompile (not vendor Agent).";
    }

    public JsonNode parameterSchema() {
        var schema = mapper.createObjectNode();
        schema.put("type", "object");
        var props = schema.putObject("properties");
        props.putObject("action").put("type", "string").putArray("enum")
                .add("providers").add("families").add("models").add("schedule");
        props.putObject("provider").put("type", "string").put("description", "Required for models; registered provider id (optional filter for schedule).");
        props.putObject("authentication_method").put("type", "string").put("description",
                "Auth route: " + ChatConfig.ANTHROPIC_AUTH_ROUTES + ". Same-provider omission inherits the selected route.")
                .putArray("enum").add("oauth").add("native").add("api-key");
        props.putObject("query").put("type", "string").put("description", "Case-insensitive model-id substring (or preferred model filter for schedule).");
        props.putObject("task_type").put("type", "string").put("description",
                "Required for action=schedule: canonical eval category or task type (coding, reasoning, grounding, long-context, memory, computer-use, structured-data, multilingual, throughput, general).");
        props.putObject("local_only").put("type", "boolean").put("description",
                "For action=schedule: restrict candidates to locally hosted models on local or paired peers.");
        props.putObject("min_free_vram_mb").put("type", "integer").put("minimum", 0).put("description",
                "For action=schedule: minimum free GPU VRAM (MB) required on the selected peer.");
        props.putObject("min_quality_score").put("type", "number").put("minimum", 0).put("maximum", 1).put("description",
                "For action=schedule: minimum eval quality score [0.0..1.0].");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) {
        return execute(mapper.convertValue(params, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
    }

    public ToolResult execute(Map<String, Object> arguments) {
        for (String selector : List.of("action", "provider", "authentication_method", "query", "task_type")) {
            if (arguments.containsKey(selector) && !(arguments.get(selector) instanceof String)) {
                return ToolResult.error(selector + " must be a string");
            }
        }
        try {
            return switch (text(arguments, "action").toLowerCase(Locale.ROOT)) {
                case "providers" -> providersResult();
                case "families" -> ToolResult.success(id(), mapper.createObjectNode()
                        .set("families", mapper.valueToTree(ModelRouting.familyCatalog())).toString());
                case "models" -> modelsResult(arguments);
                case "schedule" -> scheduleResult(arguments);
                default -> ToolResult.error("action must be providers, families, models, or schedule");
            };
        } catch (Exception failure) {
            return ToolResult.error("Route discovery failed: " + failure.getMessage()
                    + ". Correct provider/authentication_method; no account fallback was attempted.");
        }
    }

    private ToolResult scheduleResult(Map<String, Object> arguments) {
        String taskType = text(arguments, "task_type");
        if (taskType.isEmpty()) {
            return ToolResult.error("task_type is required for action=schedule (e.g. coding, reasoning, grounding, long-context, computer-use, structured-data, throughput).");
        }
        boolean localOnly = Boolean.TRUE.equals(arguments.get("local_only"));
        Long minVram = arguments.get("min_free_vram_mb") instanceof Number n ? n.longValue() : null;
        Double minScore = arguments.get("min_quality_score") instanceof Number n ? n.doubleValue() : null;
        String prefModel = text(arguments, "query");
        String reqProvider = text(arguments, "provider");

        ai.kompile.cli.main.sync.PeerTaskScheduler.ScheduleRequest req =
                new ai.kompile.cli.main.sync.PeerTaskScheduler.ScheduleRequest(
                        taskType, localOnly,
                        prefModel.isEmpty() ? null : prefModel,
                        reqProvider.isEmpty() ? null : reqProvider,
                        List.of(), List.of(), minScore, minVram, null, null, null, null, null, 10);
        ai.kompile.cli.main.sync.PeerTaskScheduler.ScheduleDecision decision =
                ai.kompile.cli.main.sync.PeerTaskRouteResolver.scheduleDirect(workDir, req);

        ObjectNode out = ai.kompile.cli.main.sync.PeerTaskScheduler.toJson(decision);
        if (decision.recommended() != null) {
            ai.kompile.cli.main.sync.PeerTaskRouteResolver.ResolvedRoute route =
                    ai.kompile.cli.main.sync.PeerTaskRouteResolver.toResolvedRoute(
                            decision.category(), decision.recommended(), decision);
            out.set("taskArguments", route.toTaskArgumentsJson(mapper));
            out.set("crawlArguments", route.toCrawlArgumentsJson(mapper));
            out.put("guidance", "Pass task_type=\"" + decision.category().id()
                    + "\" directly to task/multi_task/quorum_task/crawl_source/crawl_documents for automatic peer scheduling, "
                    + "or copy taskArguments / crawlArguments explicitly.");
        } else {
            out.put("guidance", "No peer/model matched the scheduling constraints. Relax filters or record/run evals for this category.");
        }
        return ToolResult.success(id(), out.toString());
    }

    private ToolResult providersResult() {
        ArrayNode rows = mapper.createArrayNode();
        for (ModelRouteCatalog.ProviderRoute provider : catalog().providers()) {
            ObjectNode row = rows.addObject();
            row.put("id", provider.id());
            row.put("label", provider.label());
            row.put("registered", true);
            row.put("configured", provider.configured());
            row.put("localOnly", provider.localOnly());
            row.put("authentication_method", provider.authenticationMethod());
            row.put("transport", provider.transport());
            row.put("login", provider.login());
            if (!provider.authenticationMethods().isEmpty()) {
                row.set("authentication_methods", mapper.valueToTree(provider.authenticationMethods()));
                row.put("guidance", ChatConfig.ANTHROPIC_AUTH_ROUTES + ". These are not interchangeable credentials.");
            }
        }
        ObjectNode result = mapper.createObjectNode();
        result.set("providers", rows);
        result.put("guidance", "configured marks the current chat provider, not a verified credential. Use models to check the chosen provider/auth catalog. MCP tasks use agent=kompile, not the vendor Agent tool.");
        return ToolResult.success(id(), result.toString());
    }

    private ToolResult modelsResult(Map<String, Object> arguments) {
        ModelRouteCatalog.Models catalog;
        try {
            catalog = catalog().models(text(arguments, "provider"), text(arguments, "authentication_method"),
                    text(arguments, "query"));
        } catch (IllegalArgumentException invalid) {
            return ToolResult.error(invalid.getMessage());
        } catch (ModelRouteCatalog.DiscoveryException failed) {
            return ToolResult.error(failed.getMessage());
        }
        String providerId = catalog.provider();
        SubagentConfig policy;
        try {
            policy = subagentPolicy();
        } catch (IOException invalid) {
            return ToolResult.error(invalid.getMessage() + ". No model is offered while the subagent policy cannot be read.");
        }
        // A banned model is refused at dispatch, so offering its taskArguments only costs a failed launch.
        Set<String> bans = new LinkedHashSet<>();
        int banned = 0;
        ArrayNode models = mapper.createArrayNode();
        for (LiveModelDiscovery.Model model : catalog.models()) {
            String ban = policy.matchingBan(providerId, model.id());
            if (ban != null) {
                bans.add(ban);
                banned++;
                continue;
            }
            ObjectNode row = models.addObject();
            row.put("id", model.id());
            row.set("thinkingVariants", mapper.valueToTree(model.thinkingVariants()));
            if (model.contextWindow() > 0) row.put("contextWindow", model.contextWindow());
            if (model.maxOutputTokens() > 0) row.put("maxOutputTokens", model.maxOutputTokens());
            row.put("provider", providerId);
            row.put("routesTo", providerId); // catalog route, not model-family ownership
            ObjectNode task = row.putObject("taskArguments");
            if (ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(providerId)) {
                var vref = ai.kompile.cli.main.sync.PeerModelClient.parsePeerVendorId(providerId);
                if (vref != null && vref.subagent()) {
                    task.put("peer", vref.peerName());
                    task.put("agent", model.id());
                } else {
                    task.put("provider", providerId);
                    task.put("model", model.id());
                }
            } else {
                var peerSpec = "kompile-peer".equalsIgnoreCase(providerId)
                        ? ai.kompile.cli.main.sync.PeerModelClient.parseSpec(null, model.id()) : null;
                if (peerSpec != null && peerSpec.kind() == ai.kompile.cli.main.sync.PeerModelClient.Kind.SUBAGENT) {
                    task.put("peer", peerSpec.peerName());
                    task.put("agent", peerSpec.subagentAgent() != null ? peerSpec.subagentAgent() : "kompile");
                } else {
                    task.put("provider", providerId);
                    task.put("model", model.id());
                    if (catalog.authenticationMethod() != null
                            && !"none".equalsIgnoreCase(catalog.authenticationMethod())) {
                        task.put("authentication_method", catalog.authenticationMethod());
                    }
                }
            }
        }
        ObjectNode result = mapper.createObjectNode();
        result.put("provider", providerId);
        result.put("authentication_method", catalog.describeAuthentication());
        result.put("transport", catalog.transport());
        result.put("login", catalog.login());
        result.set("models", models);
        if (banned > 0) {
            result.put("bannedModelsOmitted", banned);
            result.set("bannedBy", mapper.valueToTree(bans));
        }
        result.put("guidance", "Copy taskArguments into task; MCP also needs agent=kompile. Native chat uses role/agent_type. Do not replace Kompile dispatch with the vendor Agent tool."
                + (banned > 0 ? " " + banned + " matching model(s) are omitted because /subagent-config bans them; do not dispatch to them." : ""));
        return ToolResult.success(id(), result.toString(), Map.of("matched", models.size(), "catalogSize", catalog.catalogSize()));
    }

    // Test seam: the user-wide policy file is the same one dispatch admission reads.
    SubagentConfig subagentPolicy() throws IOException {
        return SubagentConfig.load();
    }

    private ModelRouteCatalog catalog() {
        return new ModelRouteCatalog(configuration, this::discoverModels);
    }

    // Test seam: use the exact same route as delegation, without real logins/network in unit tests.
    ModelDiscovery.Result discoverModels(ChatConfig route) {
        return ModelRouteCatalog.discover(route);
    }

    private static String text(Map<String, Object> args, String key) {
        Object value = args.get(key);
        return value instanceof String text ? text.trim() : "";
    }
}
