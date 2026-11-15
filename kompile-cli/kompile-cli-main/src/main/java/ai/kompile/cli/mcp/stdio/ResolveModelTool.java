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
    private final Supplier<ChatConfig> configuration;

    public ResolveModelTool(ObjectMapper mapper, Path workDir) {
        this(mapper, workDir, () -> {
            ChatConfig session = ChatConfig.loadParentSession();
            return session != null ? session : ChatConfig.loadOrFromEnv(workDir);
        });
    }

    public ResolveModelTool(ObjectMapper mapper, Path workDir, Supplier<ChatConfig> configuration) {
        this.mapper = mapper == null ? JsonUtils.standardMapper() : mapper;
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
                .add("providers").add("families").add("models");
        props.putObject("provider").put("type", "string").put("description", "Required for models; registered provider id.");
        props.putObject("authentication_method").put("type", "string").put("description",
                "Auth route: " + ChatConfig.ANTHROPIC_AUTH_ROUTES + ". Same-provider omission inherits the selected route.")
                .putArray("enum").add("oauth").add("native").add("api-key");
        props.putObject("query").put("type", "string").put("description", "Case-insensitive model-id substring.");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) {
        return execute(mapper.convertValue(params, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
    }

    public ToolResult execute(Map<String, Object> arguments) {
        for (String selector : List.of("action", "provider", "authentication_method", "query")) {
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
                default -> ToolResult.error("action must be providers, families, or models");
            };
        } catch (Exception failure) {
            return ToolResult.error("Route discovery failed: " + failure.getMessage()
                    + ". Correct provider/authentication_method; no account fallback was attempted.");
        }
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
            task.put("provider", providerId);
            task.put("model", model.id());
            if (catalog.authenticationMethod() != null) task.put("authentication_method", catalog.authenticationMethod());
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
