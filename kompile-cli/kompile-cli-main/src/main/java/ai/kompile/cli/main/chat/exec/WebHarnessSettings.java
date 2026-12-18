package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.CommandEnforcerCommands;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.SessionModelLadder.ModelRung;
import ai.kompile.cli.main.chat.SubagentConfigCommands;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.enforcer.BuildEnforcerPolicy;
import ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static ai.kompile.cli.main.chat.exec.WebCommandResolver.Status.*;

/** Browser adapter to the CLI's authoritative subagent policy and session ladder stores. */
public final class WebHarnessSettings {
    private WebHarnessSettings() { }

    public static ObjectNode subagents() throws IOException {
        SubagentConfig config = SubagentConfig.load();
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "subagent-config");
        data.put("maxConcurrent", config.maxConcurrent());
        // A settings query runs in a separate JVM, so its counter is not the live run's.
        data.putNull("activeCount");
        data.put("activeCountScope", "See the owning run's Activity panel; admission is per JVM.");
        data.set("bannedModels", JsonUtils.standardMapper().valueToTree(config.bannedModels()));
        data.set("failover", ladderData(config.failoverEnabled(), config.failoverRungs()));
        data.set("harness", harnessData(SubagentHarnessConfig.load()));
        try {
            data.set("routes", routesData(SubagentRoutes.load()));
        } catch (IOException unreadable) {
            // Dispatch refuses unreadable routes; the editor says so instead of hiding the policy.
            data.putNull("routes");
            data.put("routesError", "Subagent routes in " + SubagentRoutes.path()
                    + " are unreadable; saving routes here replaces them.");
        }
        return data;
    }

    /**
     * The harness caps every dispatch can only lower: token budget, context ceiling, active
     * runtime minutes (model time only; key name kept), session total, and auto-resume.
     */
    private static ObjectNode harnessData(SubagentHarnessConfig harness) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("defaultTokenBudget", harness.defaultTokenBudget());
        data.put("defaultContextCeilingTok", harness.defaultContextCeilingTok());
        data.put("defaultWallClockMinutes", harness.defaultWallClockMinutes());
        data.put("workerAutoResume", harness.workerAutoResume());
        data.put("workerResumeGraceSeconds", harness.workerResumeGraceSeconds());
        data.put("defaultSessionTokenBudget", harness.defaultSessionTokenBudget());
        return data;
    }

    /** Subagent logins by reference only: provider, auth route and stored credential NAME, never a secret. */
    private static ObjectNode routesData(SubagentRoutes routes) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        if (routes.defaultRoute() == null) data.putNull("default");
        else data.set("default", JsonUtils.standardMapper().valueToTree(routes.defaultRoute()));
        data.set("roles", JsonUtils.standardMapper().valueToTree(new TreeMap<>(routes.roleRoutes())));
        return data;
    }

    static ObjectNode failover(String sessionId, Path directory) {
        SessionModelLadder ladder = SessionModelLadder.load(sessionId, directory);
        return ladderData(ladder.enabled(), ladder.rungs());
    }

    private static ObjectNode ladderData(boolean enabled, List<ModelRung> rungs) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "failover");
        data.put("enabled", enabled);
        data.set("rungs", JsonUtils.standardMapper().valueToTree(rungs));
        return data;
    }

    public static WebCommandResolver.Resolution subagents(String arguments) {
        String rest = arguments == null ? "" : arguments.strip();
        try {
            String text;
            boolean menu = rest.isEmpty() || rest.equals("status");
            if (rest.equals("failover") || rest.startsWith("failover ")) {
                return ladder(rest.substring("failover".length()).strip(), null, null, true);
            } else if (rest.startsWith("save ")) {
                JsonNode draft = object(rest.substring(5), Set.of("maxConcurrent", "bannedModels", "failoverEnabled",
                        "failoverRungs", "harness", "routes"));
                JsonNode max = draft.path("maxConcurrent");
                if (!max.isIntegralNumber() || !max.canConvertToInt()) throw new IllegalArgumentException("maxConcurrent must be an integer");
                if (!draft.path("bannedModels").isArray()) throw new IllegalArgumentException("bannedModels must be an array");
                List<String> bans = new ArrayList<>();
                for (JsonNode ban : draft.path("bannedModels")) {
                    if (!ban.isTextual()) throw new IllegalArgumentException("Model bans must be strings");
                    bans.add(ban.textValue());
                }
                SubagentConfig config = new SubagentConfig(max.intValue(), bans,
                        bool(draft, "failoverEnabled"), rungs(draft.path("failoverRungs")));
                // Validate every part before writing any: a rejected draft changes nothing.
                SubagentHarnessConfig harness = draft.has("harness") ? harness(draft.get("harness")) : null;
                SubagentRoutes routes = draft.has("routes") ? routes(draft.get("routes")) : null;
                config.save(SubagentConfig.path());
                if (harness != null) harness.save(SubagentHarnessConfig.path());
                if (routes != null) routes.save(SubagentRoutes.path());
                text = "Subagent configuration saved; applies to new children.";
            } else {
                text = menu ? "Subagent configuration loaded. Running children are shown in Activity; concurrency is per JVM."
                        : SubagentConfigCommands.command(SubagentConfig.path(), rest);
            }
            return new WebCommandResolver.Resolution(menu ? INTERACTION_REQUIRED : COMPLETED,
                    "/subagent-config", text, null, subagents());
        } catch (IOException | IllegalArgumentException error) {
            return invalid("/subagent-config");
        }
    }

    public static ObjectNode buildEnforcer() throws IOException {
        return commandEnforcerSnapshot(CommandEnforcerCommands.Kind.BUILD, CommandEnforcerConfig.buildPath());
    }

    public static ObjectNode processEnforcer() throws IOException {
        return commandEnforcerSnapshot(CommandEnforcerCommands.Kind.PROCESS, CommandEnforcerConfig.processPath());
    }

    public static ObjectNode commandEnforcerSnapshot(CommandEnforcerCommands.Kind kind, Path path) throws IOException {
        CommandEnforcerConfig config = CommandEnforcerCommands.load(kind, path);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", kind == CommandEnforcerCommands.Kind.BUILD ? "build-enforcer" : "process-enforcer");
        data.put("enabled", config.enabled());
        data.put("path", path.toString());
        data.set("bannedPatterns", JsonUtils.standardMapper().valueToTree(config.bannedPatterns()));
        if (kind == CommandEnforcerCommands.Kind.BUILD) {
            data.set("builtInBuildTools", JsonUtils.standardMapper()
                    .valueToTree(new TreeSet<>(BuildEnforcerPolicy.BUILD_TOOL_HEADS)));
        }
        return data;
    }

    public static WebCommandResolver.Resolution buildEnforcer(String arguments) {
        return commandEnforcer(CommandEnforcerCommands.Kind.BUILD, CommandEnforcerConfig.buildPath(), arguments);
    }

    public static WebCommandResolver.Resolution processEnforcer(String arguments) {
        return commandEnforcer(CommandEnforcerCommands.Kind.PROCESS, CommandEnforcerConfig.processPath(), arguments);
    }

    public static WebCommandResolver.Resolution commandEnforcer(
            CommandEnforcerCommands.Kind kind, Path path, String arguments) {
        String rest = arguments == null ? "" : arguments.strip();
        String cmd = kind.slashCommand();
        try {
            boolean menu = rest.isEmpty() || rest.equalsIgnoreCase("status");
            String text;
            if (rest.startsWith("save ")) {
                JsonNode draft = object(rest.substring(5), Set.of("enabled", "bannedPatterns"));
                boolean enabled = bool(draft, "enabled");
                JsonNode patternsNode = draft.path("bannedPatterns");
                if (!patternsNode.isArray()) {
                    throw new IllegalArgumentException("bannedPatterns must be an array of regex strings");
                }
                List<String> patterns = new ArrayList<>();
                for (JsonNode item : patternsNode) {
                    if (!item.isTextual()) {
                        throw new IllegalArgumentException("Ban patterns must be strings");
                    }
                    patterns.add(item.textValue());
                }
                CommandEnforcerConfig updated = new CommandEnforcerConfig(enabled, patterns);
                CommandEnforcerCommands.save(kind, path, updated);
                text = kind.label() + " configuration saved; applies immediately.";
            } else if (menu) {
                CommandEnforcerConfig current = CommandEnforcerCommands.load(kind, path);
                text = CommandEnforcerCommands.status(kind, path, current);
            } else {
                text = CommandEnforcerCommands.command(kind, path, rest);
            }
            return new WebCommandResolver.Resolution(menu ? INTERACTION_REQUIRED : COMPLETED,
                    cmd, text, null, commandEnforcerSnapshot(kind, path));
        } catch (IllegalArgumentException error) {
            String msg = error.getMessage();
            String safeMessage = (msg != null && (msg.startsWith("Invalid regex pattern")
                    || msg.startsWith("Ban patterns")
                    || msg.startsWith("No ban pattern found")
                    || msg.startsWith("Usage:")))
                    ? msg
                    : "Invalid " + kind.label().toLowerCase(Locale.ROOT)
                            + " settings; no changes saved. Use status, on, off, ban <regex>, unban <regex>, clear-bans, or save <JSON>.";
            return new WebCommandResolver.Resolution(INVALID, cmd, safeMessage, null);
        } catch (IOException error) {
            return new WebCommandResolver.Resolution(INVALID, cmd,
                    "Could not read or save " + kind.label().toLowerCase(Locale.ROOT) + " settings.", null);
        }
    }

    static WebCommandResolver.Resolution ladder(String arguments, String sessionId, Path directory, boolean child) {
        String command = child ? "/subagent-config" : "/model";
        String rest = arguments == null ? "" : arguments.strip();
        String[] parts = rest.split("\\s+", 2);
        String action = parts[0];
        String value = parts.length == 2 ? parts[1] : "";
        try {
            SubagentConfig policy = child ? SubagentConfig.load() : null;
            SessionModelLadder ladder = child ? null : SessionModelLadder.load(sessionId, directory);
            boolean enabled = child ? policy.failoverEnabled() : ladder.enabled();
            List<ModelRung> routes = new ArrayList<>(child ? policy.failoverRungs() : ladder.rungs());
            boolean menu = action.isEmpty() || action.equals("status");
            if (!menu) {
                if (!child && (sessionId == null || sessionId.isBlank())) throw new IllegalArgumentException("Session required");
                switch (action) {
                    case "save" -> {
                        JsonNode draft = object(value, Set.of("enabled", "rungs"));
                        enabled = bool(draft, "enabled");
                        routes = rungs(draft.path("rungs"));
                    }
                    case "on", "off" -> { requireEmpty(value); enabled = action.equals("on"); }
                    case "clear" -> { requireEmpty(value); routes.clear(); }
                    case "remove" -> routes.remove(index(value, routes.size()));
                    case "order" -> {
                        String[] positions = value.split("\\s+");
                        if (positions.length != 2) throw new IllegalArgumentException("Expected two positions");
                        int from = index(positions[0], routes.size());
                        int to = index(positions[1], routes.size());
                        routes.add(to, routes.remove(from));
                    }
                    default -> throw new IllegalArgumentException("Unknown failover action");
                }
                if (child) new SubagentConfig(policy.maxConcurrent(), policy.bannedModels(), enabled, routes).save(SubagentConfig.path());
                else {
                    if (!action.equals("on") && !action.equals("off")) ladder.replaceRungs(routes);
                    ladder.setEnabled(enabled);
                    ladder.save();
                }
            } else requireEmpty(value);
            return new WebCommandResolver.Resolution(menu ? INTERACTION_REQUIRED : COMPLETED, command,
                    menu ? "Model failover configuration loaded. Changes are staged until Save; only credential references are stored."
                            : "Model failover configuration saved.", null,
                    ladderData(enabled, routes).put("scope", child ? "subagent" : "session"));
        } catch (IOException | IllegalArgumentException error) {
            return invalid(command);
        }
    }

    private static WebCommandResolver.Resolution invalid(String command) {
        // Parser errors can quote input, including a mistakenly pasted token. Never echo them.
        return new WebCommandResolver.Resolution(INVALID, command,
                "Invalid harness settings; no changes saved. Use the settings editor or status, on, off, clear, remove N, order N N, save <JSON>. Only credential references are accepted.", null);
    }

    private static JsonNode object(String json, Set<String> allowed) throws IOException {
        var parser = JsonUtils.standardMapper().reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        JsonNode node = parser.readTree(json);
        if (node == null || !node.isObject()) throw new IllegalArgumentException("Expected an object");
        node.fieldNames().forEachRemaining(field -> {
            if (!allowed.contains(field)) throw new IllegalArgumentException("Unexpected field");
        });
        return node;
    }

    private static boolean bool(JsonNode node, String field) {
        if (!node.path(field).isBoolean()) throw new IllegalArgumentException("Expected a boolean");
        return node.path(field).booleanValue();
    }

    private static List<ModelRung> rungs(JsonNode node) {
        if (!node.isArray()) throw new IllegalArgumentException("Expected routes array");
        List<ModelRung> routes = new ArrayList<>();
        Set<List<String>> identities = new HashSet<>();
        Set<String> fields = Set.of("provider", "model", "credentialName", "label", "thinking", "authenticationMethod");
        for (JsonNode route : node) {
            if (!route.isObject()) throw new IllegalArgumentException("Expected route object");
            route.fieldNames().forEachRemaining(field -> {
                if (!fields.contains(field)) throw new IllegalArgumentException("Unexpected route field");
            });
            ModelRung rung = new ModelRung(text(route, "provider"), text(route, "model"),
                    text(route, "credentialName"), text(route, "label"), text(route, "thinking"), text(route, "authenticationMethod"));
            if (!rung.hasModel()) throw new IllegalArgumentException("Model required");
            String auth = rung.authenticationMethod();
            if (auth != null && !Set.of("api-key", "oauth", "native").contains(auth)) throw new IllegalArgumentException("Unsupported authentication route");
            List<String> identity = java.util.Arrays.asList(rung.provider() == null ? null : rung.provider().toLowerCase(java.util.Locale.ROOT),
                    rung.model(), rung.credentialName(), auth);
            if (!identities.add(identity)) throw new IllegalArgumentException("Duplicate route");
            routes.add(rung);
        }
        return routes;
    }

    private static SubagentHarnessConfig harness(JsonNode node) {
        Set<String> fields = Set.of("defaultTokenBudget", "defaultContextCeilingTok", "defaultWallClockMinutes",
                "workerAutoResume", "workerResumeGraceSeconds", "defaultSessionTokenBudget");
        if (node == null || !node.isObject()) throw new IllegalArgumentException("Expected harness object");
        node.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) throw new IllegalArgumentException("Unexpected harness field");
        });
        long grace = count(node, "workerResumeGraceSeconds");
        if (grace > Integer.MAX_VALUE) throw new IllegalArgumentException("Grace too large");
        // A settings page that predates the session total omits it: keep the saved value.
        long sessionBudget = node.has("defaultSessionTokenBudget")
                ? count(node, "defaultSessionTokenBudget")
                : SubagentHarnessConfig.load().defaultSessionTokenBudget();
        return new SubagentHarnessConfig(count(node, "defaultTokenBudget"), count(node, "defaultContextCeilingTok"),
                count(node, "defaultWallClockMinutes"), bool(node, "workerAutoResume"), (int) grace, sessionBudget);
    }

    /** A non-negative whole number: every harness limit is a cap, and 0 disables the wall clock. */
    private static long count(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new IllegalArgumentException("Expected a non-negative integer");
        }
        return value.longValue();
    }

    private static SubagentRoutes routes(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("Expected routes object");
        node.fieldNames().forEachRemaining(field -> {
            if (!field.equals("default") && !field.equals("roles")) throw new IllegalArgumentException("Unexpected routes field");
        });
        SubagentRoutes routes = SubagentRoutes.none().withDefault(route(node.get("default")));
        JsonNode roles = node.get("roles");
        if (roles != null && !roles.isNull()) {
            if (!roles.isObject()) throw new IllegalArgumentException("Expected roles object");
            Set<String> names = new HashSet<>();
            for (var entries = roles.fields(); entries.hasNext(); ) {
                Map.Entry<String, JsonNode> role = entries.next();
                String name = role.getKey().strip().toLowerCase(Locale.ROOT);
                if (!name.matches("[a-z0-9][a-z0-9_.-]*")) throw new IllegalArgumentException("Invalid role name");
                if (!names.add(name)) throw new IllegalArgumentException("Duplicate role");
                ModelRung route = route(role.getValue());
                if (route == null) throw new IllegalArgumentException("Role route required");
                routes = routes.withRole(name, route);
            }
        }
        return routes;
    }

    /** One subagent route, or null to clear it. Its model is optional: the provider's default applies. */
    private static ModelRung route(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isObject()) throw new IllegalArgumentException("Expected route object");
        Set<String> fields = Set.of("provider", "model", "credentialName", "label", "thinking", "authenticationMethod");
        node.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) throw new IllegalArgumentException("Unexpected route field");
        });
        ModelRung route = new ModelRung(text(node, "provider"), text(node, "model"), text(node, "credentialName"),
                text(node, "label"), text(node, "thinking"), text(node, "authenticationMethod"));
        if (route.provider() == null && route.model() == null && route.credentialName() == null
                && route.authenticationMethod() == null) throw new IllegalArgumentException("Empty route");
        if (route.provider() != null && ChatProviderRegistry.find(route.provider()) == null) {
            throw new IllegalArgumentException("Unknown provider");
        }
        String auth = route.authenticationMethod();
        if (auth != null && !Set.of("api-key", "oauth", "native", "none").contains(auth.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("Unsupported authentication route");
        }
        return route;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException("Expected string");
        return value.textValue();
    }

    private static int index(String value, int size) {
        int index = Integer.parseInt(value) - 1;
        if (index < 0 || index >= size) throw new IllegalArgumentException("Position out of range");
        return index;
    }

    private static void requireEmpty(String value) {
        if (!value.isBlank()) throw new IllegalArgumentException("Unexpected arguments");
    }
}
