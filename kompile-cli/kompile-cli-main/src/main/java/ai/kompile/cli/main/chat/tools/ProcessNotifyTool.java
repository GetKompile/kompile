/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lets an agent subscribe to notifications for a background process it looked up
 * through the {@code process} tooling, instead of waiting on a one-shot monitor.
 *
 * <p>Subscriptions are per agent session: on the process's terminal state the host
 * pushes a notification (an MCP {@code notifications/message} event, or the chat's
 * process-completion wake) carrying the state, exit code, duration, output log and
 * the subscriber's optional instructions, and the subscription is consumed.</p>
 *
 * <p>Actions:
 * <ul>
 *   <li><b>subscribe</b> - Watch a process by the same id {@code process} resolves
 *       (local {@code proc-001}, mirror {@code shared-&lt;owner&gt;-&lt;id&gt;},
 *       {@code session/proc-001}, or an OS PID)</li>
 *   <li><b>unsubscribe</b> - Cancel by subscription id or process id</li>
 *   <li><b>list</b> - This agent's active subscriptions</li>
 * </ul>
 */
public class ProcessNotifyTool implements CliTool {

    private static final List<String> ACTIONS = List.of("subscribe", "unsubscribe", "list");

    private final ProcessNotificationHub hub;

    public ProcessNotifyTool(ProcessNotificationHub hub) {
        this.hub = hub;
    }

    @Override
    public String id() { return "process_notify"; }

    @Override
    public String description() {
        return "Subscribe this agent to notifications for a background process it looked up "
                + "(the ids `process list` shows: proc-001, shared-<owner>-<id>, session/proc-001, "
                + "or a numeric OS PID). Actions: subscribe (process_id required; optional message "
                + "echoed into the notification) — the host pushes one notification when the process "
                + "reaches a terminal state (completed, failed, killed, or its owning session vanished) "
                + "and consumes the subscription; a process that already ended is reported back "
                + "immediately instead of subscribed. unsubscribe (subscription_id or process_id), "
                + "list (this agent's active subscriptions). Use instead of holding a `process "
                + "action=monitor` wait: subscriptions never block the calling turn.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "subscribe, unsubscribe, or list");
        action.putArray("enum").add("subscribe").add("unsubscribe").add("list");

        ObjectNode processId = props.putObject("process_id");
        processId.put("type", "string");
        processId.put("description", "Process identifier (subscribe, unsubscribe): a local id (proc-001), "
                + "a shared mirror id (shared-<owner>-<id>), session/processId, or its OS PID");

        ObjectNode subscriptionId = props.putObject("subscription_id");
        subscriptionId.put("type", "string");
        subscriptionId.put("description", "Subscription identifier for unsubscribe (alternative to process_id)");

        ObjectNode message = props.putObject("message");
        message.put("type", "string");
        message.put("description", "Optional instructions included in the notification (subscribe)");

        ObjectNode agentName = props.putObject("agent_name");
        agentName.put("type", "string");
        agentName.put("description", "Subagents sharing one MCP connection: the same unique name used "
                + "for edit locks, so each keeps its own subscriptions");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "process"; }

    @Override
    public McpToolAnnotations mcpAnnotations() { return McpToolAnnotations.WRITE; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("");
        if (action.isEmpty()) {
            return ToolResult.error("action is required");
        }
        String subscriber = subscriber(params, context);
        switch (action) {
            case "subscribe":
                return executeSubscribe(params, subscriber);
            case "unsubscribe":
                return executeUnsubscribe(params, subscriber);
            case "list":
                return executeList(subscriber);
            default:
                return ToolResult.error("Unknown action: " + action
                        + ". Valid actions: subscribe, unsubscribe, list");
        }
    }

    /**
     * Who a subscription belongs to. Subagents share their parent's session id, so the agent is
     * part of the identity: the id a native subagent's context acts as, or the {@code agent_name}
     * a subagent behind an MCP connection passes, exactly as for edit locks.
     */
    static String subscriber(JsonNode params, ToolContext context) {
        String session = context != null && context.getSessionId() != null
                ? context.getSessionId() : "unknown";
        String agent = context != null && context.getCoordinationAgent() != null
                ? context.getCoordinationAgent()
                : params == null ? "" : params.path("agent_name").asText("").trim();
        return agent.isEmpty() ? session : session + "#" + agent;
    }

    private ToolResult executeSubscribe(JsonNode params, String subscriber) {
        String processId = params.path("process_id").asText("").trim();
        if (processId.isEmpty()) {
            return ToolResult.error("process_id is required for subscribe action");
        }
        ProcessNotificationHub.Registration registration =
                hub.subscribe(processId, subscriber, params.path("message").asText(""));
        if (registration == null) {
            return ToolResult.error("No local or shared pool process matches: " + processId
                    + ", or it is a virtual watcher with no observable exit to subscribe to. "
                    + "Run process action=list to find subscribable ids.");
        }
        if (registration.alreadyTerminal()) {
            return ToolResult.success("process_notify subscribe " + processId,
                    "Process " + processId + " already "
                            + registration.currentState() + " (exit code: "
                            + (registration.exitCode() == null ? "-" : registration.exitCode())
                            + "); no subscription kept. Read its output with process action=output.",
                    Map.of("processId", processId, "state", registration.currentState(),
                            "subscribed", false));
        }
        ProcessNotificationHub.Subscription subscription = registration.subscription();
        String scope = subscription.shared() ? "shared (owner " + subscription.ownerSession() + ")" : "local";
        String detail = "Subscribed to process " + processId + " (" + scope
                + ", subscription " + subscription.id() + "). "
                + (hub.reachesAgent()
                ? "A notification arrives when it ends; this turn is not blocked."
                : "This host can only push an MCP log notification, which is not shown to the model: "
                  + "check process action=status instead of ending the turn on this subscription.")
                + (subscription.message().isBlank() ? ""
                : "\nNotification instructions: " + subscription.message());
        return ToolResult.success("subscribed " + processId, detail,
                Map.of("subscriptionId", subscription.id(), "processId", processId,
                        "scope", subscription.shared() ? "shared" : "local", "subscribed", true));
    }

    private ToolResult executeUnsubscribe(JsonNode params, String subscriber) {
        String subscriptionId = params.path("subscription_id").asText("").trim();
        String processId = params.path("process_id").asText("").trim();
        if (subscriptionId.isEmpty() && processId.isEmpty()) {
            return ToolResult.error("subscription_id or process_id is required for unsubscribe action");
        }
        ProcessNotificationHub.Subscription removed =
                hub.unsubscribe(subscriber, subscriptionId, processId);
        if (removed == null) {
            return ToolResult.error("No active subscription for "
                    + (subscriptionId.isEmpty() ? "process " + processId : "subscription " + subscriptionId));
        }
        return ToolResult.success("unsubscribed " + removed.id(),
                "Cancelled the notification subscription " + removed.id() + " for process "
                        + removed.processId() + ".",
                Map.of("subscriptionId", removed.id(), "processId", removed.processId()));
    }

    private ToolResult executeList(String subscriber) {
        List<ProcessNotificationHub.Subscription> subscriptions = hub.list(subscriber);
        if (subscriptions.isEmpty()) {
            return ToolResult.success("No active process notification subscriptions");
        }
        StringBuilder sb = new StringBuilder();
        for (ProcessNotificationHub.Subscription subscription : subscriptions) {
            sb.append(subscription.id()).append(" · ").append(subscription.processId())
                    .append(subscription.shared() ? " · shared (owner " + subscription.ownerSession() + ")"
                            : " · local");
            if (!subscription.message().isBlank()) {
                sb.append("\n  -> ").append(subscription.message());
            }
            sb.append("\n");
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("count", subscriptions.size());
        metadata.put("ids", subscriptions.stream().map(ProcessNotificationHub.Subscription::id).toList());
        return ToolResult.success("process notification subscriptions", sb.toString().stripTrailing(), metadata);
    }
}
