/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.PolicyEnforceManager;
import ai.kompile.cli.main.chat.PolicyEnforceManager.Auditor;
import ai.kompile.cli.main.chat.ReminderManager.Scope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * {@code policy_enforce}: configures {@code /policy-enforce} so an agent can set it up — policy
 * items, the audit trigger, and the auditor's {@code task} arguments, in project or session scope.
 * It edits the same files the chat reads, so a running chat follows the change at its next turn
 * (immediately when the chat runs in this process). {@code run} needs that live chat.
 */
public class PolicyEnforceTool implements CliTool {

    private static final List<String> ACTIONS = List.of("status", "list", "add", "remove", "clear",
            "set_trigger", "reset_trigger", "set_auditor", "reset_auditor", "run");
    private static final List<String> AUDITOR_FIELDS = List.of("agent_type", "role", "model", "thinking",
            "provider", "authentication_method", "purpose");

    private final ObjectMapper mapper;

    public PolicyEnforceTool() {
        this(JsonUtils.standardMapper());
    }

    public PolicyEnforceTool(ObjectMapper mapper) {
        this.mapper = mapper == null ? JsonUtils.standardMapper() : mapper;
    }

    @Override
    public String id() {
        return "policy_enforce";
    }

    @Override
    public String description() {
        return "Configure /policy-enforce: periodic policy-adherence audits of a long chat by a task subagent; "
                + "a violation interrupts the agent with what to fix. Actions: status, list, add (item), "
                + "remove (number), clear, set_trigger (every: '10' turns, a /loop duration '30m'/'2h', or 'off'), "
                + "reset_trigger, set_auditor (agent_type or role, model, thinking, provider, authentication_method, "
                + "purpose — copy taskArguments from resolve_model; replaces the scope's auditor), reset_auditor, "
                + "run (audit now; needs the live chat). scope=project (default; every chat in the project) or "
                + "session (session_id, default the calling chat). Nothing is audited while no item exists.";
    }

    @Override
    public String compactHint() {
        return "Policy audits: action=status|add|remove|set_trigger|set_auditor|run, scope=project|session; "
                + "set_auditor takes task args (copy resolve_model taskArguments).";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string").putArray("enum");
        ACTIONS.forEach(actions::add);
        props.putObject("scope").put("type", "string").put("description",
                "project (default): every chat in this project. session: one chat's own settings, which "
                        + "override the project's trigger and auditor.").putArray("enum").add("project").add("session");
        props.putObject("session_id").put("type", "string").put("description",
                "Chat session for scope=session and run; default the calling session.");
        props.putObject("item").put("type", "string").put("description", "add: the policy item text.");
        props.putObject("number").put("type", "integer").put("description", "remove: the item number from list.");
        props.putObject("every").put("type", "string").put("description",
                "set_trigger: turn count ('10'), /loop duration ('30m', '2h30m'; minimum 1m), or 'off'.");
        props.putObject("agent_type").put("type", "string").put("description",
                "set_auditor: subagent type (default code-reviewer); not with role.");
        props.putObject("role").put("type", "string").put("description", "set_auditor: named role instead of agent_type.");
        props.putObject("model").put("type", "string").put("description", "set_auditor: model id (resolve_model).");
        props.putObject("thinking").put("type", "string").put("description",
                "set_auditor: reasoning effort, one of the model's thinkingVariants.");
        props.putObject("provider").put("type", "string").put("description", "set_auditor: registered provider id.");
        props.putObject("authentication_method").put("type", "string").put("description",
                "set_auditor: auth route.").putArray("enum").add("oauth").add("native").add("api-key");
        props.putObject("purpose").put("type", "string").put("description",
                "set_auditor: workflow purpose (only while a workflow team is active).");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "policy_enforce";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) {
        String action = params.path("action").asText("status").strip().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown action '" + action + "'. Use: " + String.join(", ", ACTIONS));
        }
        for (String field : List.of("scope", "session_id", "item", "every")) {
            if (params.hasNonNull(field) && !params.get(field).isTextual()) return ToolResult.error(field + " must be a string");
        }
        for (String field : AUDITOR_FIELDS) {
            if (params.hasNonNull(field) && !params.get(field).isTextual()) return ToolResult.error(field + " must be a string");
        }
        String scopeName = params.path("scope").asText("project").strip().toLowerCase(Locale.ROOT);
        Scope scope = switch (scopeName) {
            case "project", "global" -> Scope.PROJECT;
            case "session" -> Scope.SESSION;
            default -> null;
        };
        if (scope == null) return ToolResult.error("scope must be project or session");
        String sessionId = params.path("session_id").asText("").strip();
        if (sessionId.isEmpty()) sessionId = context == null ? null : context.getSessionId();
        if (scope == Scope.SESSION && (sessionId == null || sessionId.isBlank())) {
            return ToolResult.error("scope=session needs session_id (no calling session is known)");
        }

        PolicyEnforceManager live = PolicyEnforceManager.live(sessionId);
        PolicyEnforceManager policy = live != null ? live
                : PolicyEnforceManager.builder(mapper, sessionId, workingDirectory(context)).build();
        try {
            return switch (action) {
                case "status", "list" -> success(null, policy, sessionId);
                case "add" -> add(policy, scope, params.path("item").asText("").strip(), sessionId);
                case "remove" -> remove(policy, scope, params.path("number"), sessionId);
                case "clear" -> success(policy.clearItems(scope), policy, sessionId);
                case "set_trigger" -> {
                    String every = params.path("every").asText("").strip();
                    if (every.isEmpty()) yield ToolResult.error("set_trigger needs every ('10', '30m', or 'off')");
                    String invalid = PolicyEnforceManager.validateTrigger(every);
                    yield invalid != null ? ToolResult.error(invalid)
                            : success(policy.setTrigger(scope, every), policy, sessionId);
                }
                case "reset_trigger" -> success(policy.resetTrigger(scope), policy, sessionId);
                case "set_auditor" -> setAuditor(policy, scope, params, sessionId);
                case "reset_auditor" -> success(policy.resetAuditor(scope), policy, sessionId);
                case "run" -> run(live, sessionId);
                default -> throw new IllegalStateException(action);
            };
        } catch (IOException e) {
            return ToolResult.error("Could not update " + scope.displayName() + " policy enforcement: " + e.getMessage());
        }
    }

    private ToolResult add(PolicyEnforceManager policy, Scope scope, String item, String sessionId) throws IOException {
        if (item.isEmpty()) return ToolResult.error("add needs item");
        int before = policy.scopeConfig(scope).items().size();
        String message = policy.addItem(scope, item);
        if (policy.scopeConfig(scope).items().size() == before) return ToolResult.error(message);
        return success(message, policy, sessionId);
    }

    private ToolResult remove(PolicyEnforceManager policy, Scope scope, JsonNode number, String sessionId) throws IOException {
        int count = policy.scopeConfig(scope).items().size();
        if (!number.canConvertToInt() || number.asInt() < 1 || number.asInt() > count) {
            return ToolResult.error("remove needs number from 1 through " + count + " (the " + scope.displayName()
                    + " items in list order)");
        }
        return success(policy.removeItem(scope, Integer.toString(number.asInt())), policy, sessionId);
    }

    private ToolResult setAuditor(PolicyEnforceManager policy, Scope scope, JsonNode params, String sessionId)
            throws IOException {
        String agentType = params.path("agent_type").asText("").strip();
        String role = params.path("role").asText("").strip();
        if (!agentType.isEmpty() && !role.isEmpty()) return ToolResult.error("Specify either role or agent_type, not both.");
        Auditor auditor = new Auditor(agentType, role, params.path("model").asText(""), params.path("thinking").asText(""),
                params.path("provider").asText(""), params.path("authentication_method").asText(""),
                params.path("purpose").asText(""));
        String invalid = auditor.validate();
        if (invalid != null) return ToolResult.error(invalid);
        return success(policy.setAuditor(scope, auditor), policy, sessionId);
    }

    private ToolResult run(PolicyEnforceManager live, String sessionId) throws IOException {
        if (live == null || !live.isLive()) {
            return ToolResult.error("run needs the live chat" + (sessionId == null ? "" : " for session " + sessionId)
                    + " in this process; the configuration is saved and audits fire on its trigger. In the chat, "
                    + "/policy-enforce run audits now.");
        }
        String message = live.runNow();
        return message.startsWith("Policy audit #") ? success(message, live, sessionId) : ToolResult.error(message);
    }

    private ToolResult success(String message, PolicyEnforceManager policy, String sessionId) throws IOException {
        ObjectNode result = mapper.createObjectNode();
        if (message != null) result.put("message", message);
        result.set("status", status(policy, sessionId));
        return ToolResult.success(id(), result.toPrettyString());
    }

    private ObjectNode status(PolicyEnforceManager policy, String sessionId) throws IOException {
        ObjectNode status = mapper.createObjectNode();
        if (sessionId != null) status.put("session_id", sessionId);
        status.put("live", policy.isLive());
        status.put("trigger", policy.describeTrigger());
        ObjectNode effective = status.putObject("auditor");
        Auditor auditor = policy.effectiveAuditor();
        effective.put("describe", auditor.describe());
        effective.set("taskArguments", mapper.valueToTree(auditor.taskArguments()));
        int itemCount = 0;
        for (Scope scope : List.of(Scope.PROJECT, Scope.SESSION)) {
            PolicyEnforceManager.ScopeConfig config = policy.scopeConfig(scope);
            ObjectNode node = status.putObject(scope == Scope.PROJECT ? "project" : "session");
            node.set("items", mapper.valueToTree(config.items()));
            if (config.every() != null) node.put("every", config.every());
            if (config.auditor() != null) node.set("auditor", mapper.valueToTree(config.auditor().taskArguments()));
            itemCount += config.items().size();
        }
        status.put("active", itemCount > 0 && !"off".equals(policy.describeTrigger()));
        if (itemCount == 0) status.put("note", "No policy items, so nothing is audited until one is added.");
        if (policy.lastResult() != null) status.put("lastAudit", policy.lastResult());
        if (policy.isAuditing()) status.put("auditRunning", true);
        return status;
    }

    private static Path workingDirectory(ToolContext context) {
        Path directory = context == null ? null : context.getWorkingDirectory();
        return directory != null ? directory : Path.of("").toAbsolutePath();
    }
}
