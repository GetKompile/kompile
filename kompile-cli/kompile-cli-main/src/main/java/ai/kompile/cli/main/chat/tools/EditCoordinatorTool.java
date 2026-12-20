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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.coordination.*;
import ai.kompile.cli.main.coordination.CoordinationStateManager.AgentEditGuard;
import ai.kompile.cli.main.project.LocalSubprocessWatchdog;
import ai.kompile.cli.main.sync.PeerAgentAddress;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.SyncPeerStore;
import ai.kompile.utils.FormatUtils;
import ai.kompile.utils.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;

/**
 * Agent message-passing and coordination framework. The historical tool id remains
 * {@code edit_coordinator} for compatibility, while edit locks are now one capability
 * alongside peer messages, process presence, and system-wide high-memory activities.
 *
     * <p>Actions: register_edit, release_edit, query_edits, query_processes,
     * register_agent, query_agents, send_message, broadcast_message, read_messages,
     * ack_message, preflight_activity, query_activities, release_activity,
     * acquire_lock, release_lock, query_locks,
     * publish_process, unpublish_process, awareness, status.
 */
public class EditCoordinatorTool implements CliTool {

    private final CoordinationStateManager coordinator;

    /** Kompile home whose paired peers cross-host mail goes to; null resolves the user's home. */
    private volatile Path peerHome;

    public EditCoordinatorTool(CoordinationStateManager coordinator) {
        this.coordinator = coordinator;
    }

    /** Use {@code home}'s peer pairings for cross-host agent mail (tests, isolated profiles). */
    public EditCoordinatorTool withPeerHome(Path home) {
        this.peerHome = home;
        return this;
    }

    private PeerService peerService() {
        Path home = peerHome != null ? peerHome : KompileHome.homeDirectory().toPath();
        return new PeerService(home, coordinator.getProjectRoot(), coordinator);
    }

    /** The coordinator this tool mediates (shell gate fallback, releaseAgentLocks). */
    public CoordinationStateManager coordinator() {
        return coordinator;
    }

    @Override
    public String id() { return "edit_coordinator"; }

    @Override
    public String description() {
        return "Agent message bus and coordination framework (legacy id: edit_coordinator). "
                + "Agents exchange durable direct/broadcast messages, publish work, coordinate files, "
                + "and inspect the user-wide high-memory activity lane.\n\n"
                + "Edit locks are advisory and self-healing: a lock whose holder is gone "
                + "(expired presence or dead PID) is evicted automatically by the next "
                + "coordination read — no release_edit or MCP round-trip is needed. "
                + "CLI escape hatch: kompile edit-coordinator release --all.\n\n"
                + "REQUIRED WORKFLOW when multiple agents may edit files:\n"
                + "1. register_agent — announce what you're working on\n"
                + "2. query_edits — check if target files are locked by another agent\n"
                + "3. register_edit — lock the file before editing (returns lock_id)\n"
                + "4. (do your edits)\n"
                + "5. release_edit — release the lock using the lock_id\n\n"
                + "Blocked on a file another agent holds? monitor_edit (file_path or lock_id) wakes "
                + "you when that lock is released, expires, or its holder dies — a freed file is "
                + "advisory, not reserved, so re-run query_edits before registering. unmonitor_edit "
                + "cancels a monitor; query_edit_monitors lists them.\n\n"
                + "Editing SEVERAL files (e.g. before edit_batch/edit_patch)? Use register_edits with "
                + "file_paths to lock them all in ONE call (all-or-nothing unless allow_partial=true), "
                + "then release_edits with lock_ids when done.\n\n"
                + "Lock ownership is (session, agent_name). Subagents that share ONE MCP connection "
                + "(e.g. Claude Code Task subagents) share its session, so each MUST pass its own "
                + "agent_name to register_edit(s)/release_edit(s): a file held by a sibling agent then "
                + "reports CONFLICT, the same agent_name re-acquires idempotently, and only the owning "
                + "agent_name can release. Without agent_name a lock is session-level (shared by every "
                + "caller of the session, no intra-session arbitration). Pass the same agent_name to "
                + "edit/write/edit_batch/edit_patch: before writing they renew your lease and verify "
                + "your locks, and REFUSE (CONFLICT, file untouched) a file held by another live agent "
                + "or session; without agent_name they only warn about other sessions' locks. "
                + "Arbitrate with register_edit(s) BEFORE editing.\n\n"
                + "Agent locks have a LEASE (harness-config.json editLockLeaseSeconds, default 600s): every "
                + "edit_coordinator call and edit/write/edit_batch/edit_patch call under your agent_name "
                + "renews it synchronously; a lock whose agent shows no activity for a full lease becomes "
                + "stale and another agent can take the file — your next edit of it then fails with "
                + "CONFLICT naming the new holder. A call that finds the coordinator busy past its "
                + "bounded wait fails with an error and changes nothing; retry it. In-process subagents' "
                + "locks are released when they finish. Release your locks when done anyway.\n\n"
                + "High-memory builds, tests, crawls, model work, and indexing are preflighted "
                + "automatically by the harness; blocked launches install a one-shot resource watch. "
                + "preflight_activity is dry; watch_activity explicitly watches peer work and RAM/GPU capacity. "
                + "Native chat wakes automatically; external MCP agents must hold wait_for_activity open "
                + "and repeat it on timeout instead of ending their turn. query_activity_waits lists this "
                + "session's watches; cancel_activity_wait cancels one. Watches end on host shutdown "
                + "or after 24 hours, and never launch work or reserve capacity.\n\n"
                + "Edit-lock monitors follow the same rule: native chat wakes automatically; external "
                + "MCP agents hold a bounded wait on the monitor instead of ending their turn.\n\n"
                + "Named locks serialize work that spans several calls (a build lane, a device, a deploy): "
                + "acquire_lock lock_name=<name> takes the lock or queues this session in arrival order; "
                + "release_lock hands it to the first waiter, who is woken with a coordinator notice; the "
                + "holder is told when someone starts waiting. query_locks lists holders and queues. A "
                + "script takes the same lock with `kompile edit-coordinator lock-hold --name <name>` "
                + "(held until the script exits) and a script you start while holding the lock runs "
                + "under it. Never build a lock from flock, lock files or waiter scripts.\n\n"
                + "Other actions: awareness (one-call cross-agent/resource snapshot with risks and next steps), "
                + "query_processes (see running background processes), query_agents (see all active agents; "
                + "peer=<name>|all also lists agents on paired peer hosts as peer__<peer>__<session> ids), "
                + "cross-host mail: send_message to a peer__<peer>__<session> id (or with peer=<name>) is "
                + "relayed over the encrypted peer link into that agent's mailbox, and mail from a peer "
                + "arrives from such an id, so a normal send_message reply_to=<id> answers it, "
                + "send_message/broadcast_message/read_messages/ack_message (durable project-local bus; "
                + "pending mail refuses your other tool calls until read and acknowledged, and a message "
                + "marked 'reply expected' until you answer it with send_message reply_to=<id>; "
                + "send_message is retried 3 times and its sender woken when unacknowledged or unanswered; "
                + "send_message expects a reply only when you set expect_reply=true; "
                + "broadcast_message topic=<t> reaches only peers that subscribed with subscribe_topics, "
                + "and requires_ack=false delivers it as informational mail the recipient's model is "
                + "never interrupted for; read_messages ack=true acknowledges what it returns and "
                + "preview=true lists first lines only), "
                + "message_status (whether a message you sent is still pending, was taken by its "
                + "recipient, or expired — an expiry.notice is mailed to you when it expires), "
                + "query_activities/release_activity (system-wide high-memory reservations), "
                + "publish_process/unpublish_process (track background work), status (combined dashboard).";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description",
                "Action to perform: register_edit, release_edit, register_edits, release_edits, "
                        + "query_edits, query_processes, "
                        + "register_agent, query_agents, send_message, broadcast_message, subscribe_topics, "
                        + "read_messages, ack_message, ack_all, message_status, "
                        + "monitor_edit, unmonitor_edit, query_edit_monitors, "
                        + "preflight_activity, watch_activity, wait_for_activity, query_activity_waits, cancel_activity_wait, "
                        + "query_activities, release_activity, "
                        + "acquire_lock, release_lock, query_locks, "
                        + "publish_process, unpublish_process, awareness, status");
        action.putArray("enum")
                .add("register_edit").add("release_edit")
                .add("register_edits").add("release_edits")
                .add("query_edits").add("query_processes")
                .add("register_agent").add("query_agents")
                .add("send_message").add("broadcast_message").add("subscribe_topics")
                .add("read_messages").add("ack_message").add("ack_all").add("message_status")
                .add("monitor_edit").add("unmonitor_edit").add("query_edit_monitors")
                .add("preflight_activity").add("query_activities").add("release_activity")
                .add("watch_activity").add("wait_for_activity")
                .add("query_activity_waits").add("cancel_activity_wait")
                .add("acquire_lock").add("release_lock").add("query_locks")
                .add("publish_process").add("unpublish_process")
                .add("awareness").add("status");

        ObjectNode filePath = props.putObject("file_path");
        filePath.put("type", "string");
        filePath.put("description", "File path for register_edit or query_edits filter; "
                + "monitor_edit target (with lock_id it identifies which of the file's locks to watch)");

        ObjectNode filePaths = props.putObject("file_paths");
        filePaths.put("type", "array");
        filePaths.putObject("items").put("type", "string");
        filePaths.put("description", "File paths for register_edits — locks them all in one call");

        ObjectNode lockIds = props.putObject("lock_ids");
        lockIds.put("type", "array");
        lockIds.putObject("items").put("type", "string");
        lockIds.put("description", "Full lock IDs for release_edits — releases them all in one call "
                + "(only locks you own; pass the same agent_name you registered with)");

        ObjectNode allowPartial = props.putObject("allow_partial");
        allowPartial.put("type", "boolean");
        allowPartial.put("description",
                "register_edits: lock the conflict-free files even when others conflict "
                        + "(default false = all-or-nothing)");

        ObjectNode monitorMessage = props.putObject("monitor_message");
        monitorMessage.put("type", "string");
        monitorMessage.put("description", "Optional wake-up instructions carried on monitor_edit "
                + "(e.g. 'retry registering the lock, then apply my edit')");

        ObjectNode monitorId = props.putObject("monitor_id");
        monitorId.put("type", "string");
        monitorId.put("description", "Edit-lock monitor ID for unmonitor_edit "
                + "(returned by monitor_edit; also listed by query_edit_monitors)");

        ObjectNode editType = props.putObject("edit_type");
        editType.put("type", "string");
        editType.put("description", "Type of edit: 'edit' or 'write' (default: edit)");

        ObjectNode lockId = props.putObject("lock_id");
        lockId.put("type", "string");
        lockId.put("description", "Full lock ID returned by register_edit (also listed by query_edits/awareness), "
                + "used for release_edit; only the owner can release it");

        ObjectNode task = props.putObject("task");
        task.put("type", "string");
        task.put("description", "What this agent is working on (for register_agent)");

        ObjectNode agentName = props.putObject("agent_name");
        agentName.put("type", "string");
        agentName.put("description", "Agent name. register_agent: labels this session's presence. "
                + "register_edit/register_edits/release_edit/release_edits: also SCOPES LOCK OWNERSHIP "
                + "within the session — subagents sharing one MCP connection must each pass a distinct "
                + "agent_name so their locks conflict; the same agent_name re-acquires and is required "
                + "to release. Any call with your agent_name renews the lease of your locks (they go "
                + "stale after a lease without activity, and another agent may then take the file). "
                + "Omit for a session-level lock shared by every caller in the session (no lease).");

        ObjectNode toolSessionId = props.putObject("tool_session_id");
        toolSessionId.put("type", "string");
        toolSessionId.put("description",
                "Tool-call/transcript session correlated with this coordination agent (defaults to current tool session)");

        ObjectNode roleName = props.putObject("role_name");
        roleName.put("type", "string");
        roleName.put("description", "Optional Kompile role or agent profile for register_agent");

        ObjectNode parentSessionId = props.putObject("parent_session_id");
        parentSessionId.put("type", "string");
        parentSessionId.put("description",
                "Optional parent coordination session for register_agent; inherited automatically by spawned agents");

        ObjectNode includeStale = props.putObject("include_stale");
        includeStale.put("type", "boolean");
        includeStale.put("description", "Include stale/expired entries in query results (default: false)");

        ObjectNode targetSessionId = props.putObject("target_session_id");
        targetSessionId.put("type", "string");
        targetSessionId.put("description", "Recipient coordination session ID for send_message; a "
                + "peer__<peer>__<session> id (from query_agents peer=..., or the sender of peer mail) is "
                + "delivered to that agent on the paired peer host");

        ObjectNode peerParam = props.putObject("peer");
        peerParam.put("type", "string");
        peerParam.put("description", "Paired peer host name (see `kompile peer list`). query_agents: list "
                + "that host's agents, or 'all' for every paired host. send_message: deliver "
                + "target_session_id on that host instead of this project");

        ObjectNode message = props.putObject("message");
        message.put("type", "string");
        message.put("description", "Message body for send_message (maximum 64 KiB UTF-8)");

        ObjectNode messageKind = props.putObject("message_kind");
        messageKind.put("type", "string");
        messageKind.put("description", "Message kind such as message, request, response, notice, or cancel");

        ObjectNode replyTo = props.putObject("reply_to");
        replyTo.put("type", "string");
        replyTo.put("description", "Message ID this delivery replies to; answering a message that "
                + "expects a reply requires it");

        ObjectNode expectReply = props.putObject("expect_reply");
        expectReply.put("type", "boolean");
        expectReply.put("description", "send_message: whether the recipient must answer (default false; "
                + "set true only when you need an answer — the recipient's other tool calls stay "
                + "refused until it replies, and you are woken if no reply comes within 10 minutes)");

        ObjectNode messageId = props.putObject("message_id");
        messageId.put("type", "string");
        messageId.put("description", "Message ID to remove from this session's mailbox with ack_message, "
                + "or a message you sent to look up with message_status");

        ObjectNode maxResults = props.putObject("max_results");
        maxResults.put("type", "integer");
        maxResults.put("description", "Maximum pending messages returned by read_messages (default 20, maximum 100)");

        ObjectNode ackRead = props.putObject("ack");
        ackRead.put("type", "boolean");
        ackRead.put("description", "read_messages: acknowledge every message returned in the same call — "
                + "reads and acks in one round trip; messages marked REPLY EXPECTED still owe a reply");

        ObjectNode preview = props.putObject("preview");
        preview.put("type", "boolean");
        preview.put("description", "read_messages: list id/from/kind plus only the first line of each "
                + "message, to triage before pulling full text");

        ObjectNode topic = props.putObject("topic");
        topic.put("type", "string");
        topic.put("description", "broadcast_message: deliver only to active peers that subscribed to this "
                + "topic with subscribe_topics (letters, digits, '.', '_' or '-'); without a topic every "
                + "active peer receives the broadcast");

        ObjectNode requiresAck = props.putObject("requires_ack");
        requiresAck.put("type", "boolean");
        requiresAck.put("description", "broadcast_message: false delivers the broadcast as informational "
                + "mail — shown and acknowledged without a model turn, its full text never reaching the "
                + "recipient's model. Default true (queued into each recipient like today)");

        ObjectNode topics = props.putObject("topics");
        topics.put("type", "array");
        topics.putObject("items").put("type", "string");
        topics.put("description", "subscribe_topics: topic names to subscribe this mailbox to (replaces the "
                + "previous set; at most 16; an empty array unsubscribes all)");

        ObjectNode activityId = props.putObject("activity_id");
        activityId.put("type", "string");
        activityId.put("description", "System activity reservation ID for release_activity");

        props.putObject("tool_name").put("type", "string")
                .put("description", "preflight_activity/watch_activity: target tool name; use with tool_arguments to apply /resources rules");
        props.putObject("tool_arguments").put("type", "object")
                .put("description", "Exact arguments of the proposed tool call, including command for bash or action=launch for process");
        ObjectNode activityKind = props.putObject("activity_kind");
        activityKind.put("type", "string");
        activityKind.put("description", "preflight_activity/watch_activity kind: build, test, crawl, model, benchmark, or index");

        props.putObject("wait_id").put("type", "string")
                .put("description", "Resource watch id for wait_for_activity or cancel_activity_wait");
        props.putObject("timeout_seconds").put("type", "integer").put("default", 25)
                .put("minimum", 1).put("maximum", 300)
                .put("description", "Held wait timeout; repeat wait_for_activity on WAITING without relaunching work");

        props.putObject("lock_name").put("type", "string")
                .put("description", "Named lock for acquire_lock/release_lock: 1-64 letters, digits, '.', '_' or '-'. "
                        + "Sessions that guard the same work must use the same name");
        props.putObject("purpose").put("type", "string")
                .put("description", "acquire_lock: what the lock is wanted for (shown to the holder and to waiters). "
                        + "release_lock with force=true: the reason, sent to the holder it is taken from");
        props.putObject("wait_seconds").put("type", "integer").put("default", 0)
                .put("description", "acquire_lock: keep the call open up to this long (max 600) for the lock to be "
                        + "handed over. 0 returns at once; the place in the queue is kept either way");
        props.putObject("force").put("type", "boolean")
                .put("description", "release_lock: take the lock from another session. Only on the user's "
                        + "instruction; requires purpose, and the holder is told");

        ObjectNode processId = props.putObject("process_id");
        processId.put("type", "string");
        processId.put("description", "Process ID for publish_process/unpublish_process");

        ObjectNode command = props.putObject("command");
        command.put("type", "string");
        command.put("description", "Command string for publish_process");

        ObjectNode procDescription = props.putObject("description");
        procDescription.put("type", "string");
        procDescription.put("description", "Description for publish_process");

        ObjectNode pid = props.putObject("pid");
        pid.put("type", "integer");
        pid.put("description", "OS process ID for publish_process");

        ObjectNode state = props.putObject("state");
        state.put("type", "string");
        state.put("description", "Process state for publish_process: RUNNING, COMPLETED, FAILED, KILLED");

        ObjectNode outputFile = props.putObject("output_file");
        outputFile.put("type", "string");
        outputFile.put("description", "Output file path for publish_process");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "edit_coordinator"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("");
        if (action.isEmpty()) {
            return ToolResult.error("action is required");
        }
        // Any edit_coordinator call made under an agent identity is that agent's activity: it
        // renews the lease of every edit lock the agent holds in this session, synchronously,
        // before the action runs. register_edit(s) renew inside their own acquire critical
        // section; every other action renews here and is refused when the coordinator stays
        // busy, so an agent is never told it is active while its leases were not moved.
        String agent = lockOwner(params, context);
        if (agent != null && !"register_edit".equals(action) && !"register_edits".equals(action)
                && !coordinator.renewAgentLease(agent)) {
            return ToolResult.error("Coordinator busy: could not renew the edit-lock lease of agent '"
                    + agent + "' within the coordinator's bounded wait; " + action
                    + " was not performed and nothing was changed — retry.");
        }

        switch (action) {
            case "register_edit":
                return executeRegisterEdit(params, context);
            case "release_edit":
                return executeReleaseEdit(params, context);
            case "register_edits":
                return executeRegisterEdits(params, context);
            case "release_edits":
                return executeReleaseEdits(params, context);
            case "query_edits":
                return executeQueryEdits(params, context);
            case "query_processes":
                return executeQueryProcesses();
            case "monitor_edit":
                return executeMonitorEdit(params, context);
            case "unmonitor_edit":
                return executeUnmonitorEdit(params, context);
            case "query_edit_monitors":
                return executeQueryEditMonitors(params, context);
            case "register_agent":
                return executeRegisterAgent(params, context);
            case "query_agents":
                if (!params.path("peer").asText("").isBlank()) return executeQueryPeerAgents(params);
                return executeQueryAgents(params);
            case "send_message":
                return executeSendMessage(params, context);
            case "broadcast_message":
                return executeBroadcastMessage(params, context);
            case "subscribe_topics":
                return executeSubscribeTopics(params, context);
            case "read_messages":
                return executeReadMessages(params, context);
            case "ack_message":
                return executeAckMessage(params, context);
            case "ack_all":
                return executeAckAll(context);
            case "message_status":
                return executeMessageStatus(params);
            case "preflight_activity":
                return executePreflightActivity(params, context);
            case "watch_activity":
            case "wait_for_activity":
            case "query_activity_waits":
            case "cancel_activity_wait":
                return executeActivityWait(action, params, context);
            case "query_activities":
                return executeQueryActivities();
            case "release_activity":
                return executeReleaseActivity(params);
            case "acquire_lock":
                return executeAcquireLock(params, context);
            case "release_lock":
                return executeReleaseLock(params, context);
            case "query_locks":
                return executeQueryLocks();
            case "publish_process":
                return executePublishProcess(params);
            case "unpublish_process":
                return executeUnpublishProcess(params);
            case "awareness":
                return executeAwareness(context);
            case "status":
                return executeStatus();
            default:
                return ToolResult.error("Unknown action: " + action
                        + ". Valid: register_edit, release_edit, register_edits, release_edits, "
                        + "query_edits, query_processes, "
                        + "monitor_edit, unmonitor_edit, query_edit_monitors, "
                        + "register_agent, query_agents, send_message, broadcast_message, subscribe_topics, "
                        + "read_messages, ack_message, ack_all, message_status, "
                        + "preflight_activity, watch_activity, wait_for_activity, query_activity_waits, cancel_activity_wait, "
                        + "query_activities, release_activity, "
                        + "acquire_lock, release_lock, query_locks, "
                        + "publish_process, unpublish_process, awareness, status");
        }
    }

    private ToolResult executeRegisterEdit(JsonNode params, ToolContext context) throws ToolExecutionException {
        String filePath = params.path("file_path").asText("");
        if (filePath.isEmpty()) {
            return ToolResult.error("file_path is required for register_edit");
        }

        // Resolve to absolute path
        String absolutePath = context.resolvePath(filePath).toAbsolutePath().toString();
        String editType = params.path("edit_type").asText("edit");
        String owner = lockOwner(params, context);

        EditLockResult result = coordinator.tryAcquireEditLock(
                absolutePath, editType, owner, lockLabel(params, owner));

        if (result.isBusy()) {
            return ToolResult.error(result.getConflictMessage());
        }
        if (result.hasConflict()) {
            EditLockEntry conflict = result.getConflictEntry();
            StringBuilder sb = new StringBuilder();
            sb.append("CONFLICT: ").append(result.getConflictMessage()).append("\n");
            sb.append("  Held by: ").append(conflict.getAgentName())
                    .append(" (session: ").append(conflict.getSessionId()).append(")\n");
            sb.append("  Edit type: ").append(conflict.getEditType()).append("\n");
            sb.append("  Since: ").append(formatAge(conflict.getAcquiredAt())).append("\n");
            sb.append("  Lock id: ").append(conflict.getLockId());

            return ToolResult.success("conflict", sb.toString(),
                    Map.of("status", "conflict",
                            "conflictSession", conflict.getSessionId(),
                            "conflictAgent", conflict.getAgentName(),
                            "conflictLockId", conflict.getLockId()));
        }

        return ToolResult.success("acquired", "Edit lock acquired on " + absolutePath
                        + " — lock_id " + result.getLockId() + ownerSuffix(owner),
                Map.of("status", "acquired", "lockId", result.getLockId()));
    }

    private ToolResult executeReleaseEdit(JsonNode params, ToolContext context) {
        String lockId = params.path("lock_id").asText("");
        if (lockId.isEmpty()) {
            return ToolResult.error("lock_id is required for release_edit");
        }

        CoordinationStateManager.ReleaseResult result =
                coordinator.releaseEditLock(lockId, lockOwner(params, context));
        return switch (result.status()) {
            case RELEASED -> ToolResult.success("released", result.message(),
                    Map.of("status", "released", "lockId", lockId));
            case NOT_FOUND -> ToolResult.success("not_found", result.message(),
                    Map.of("status", "not_found", "lockId", lockId));
            // Refusals are errors: the lock is still held and must not be treated as released.
            case NOT_OWNER, FAILED -> ToolResult.error(result.message());
        };
    }

    private ToolResult executeRegisterEdits(JsonNode params, ToolContext context) throws ToolExecutionException {
        JsonNode filePaths = params.path("file_paths");
        if (!filePaths.isArray() || filePaths.isEmpty()) {
            return ToolResult.error("file_paths (non-empty array) is required for register_edits");
        }
        List<String> absolutePaths = new ArrayList<>();
        for (JsonNode p : filePaths) {
            String raw = p.asText("");
            if (raw.isEmpty()) {
                return ToolResult.error("file_paths entries must be non-empty strings");
            }
            absolutePaths.add(context.resolvePath(raw).toAbsolutePath().toString());
        }
        String editType = params.path("edit_type").asText("edit");
        String owner = lockOwner(params, context);
        boolean allowPartial = params.path("allow_partial").asBoolean(false);

        CoordinationStateManager.BatchAcquireResult batch = coordinator.tryAcquireEditLocks(
                absolutePaths, editType, owner, lockLabel(params, owner), allowPartial);
        if (batch.busy()) {
            return ToolResult.error(batch.results().values().iterator().next().getConflictMessage());
        }

        StringBuilder sb = new StringBuilder();
        Map<String, Object> lockIds = new LinkedHashMap<>();
        for (Map.Entry<String, EditLockResult> e : batch.results().entrySet()) {
            EditLockResult r = e.getValue();
            if (r.isAcquired()) {
                sb.append("acquired  ").append(e.getKey()).append(" — lock_id ").append(r.getLockId()).append('\n');
                lockIds.put(e.getKey(), r.getLockId());
            } else if (r.hasConflict()) {
                EditLockEntry c = r.getConflictEntry();
                sb.append("CONFLICT  ").append(e.getKey())
                        .append(" — held by ").append(c != null ? c.getAgentName() : "unknown")
                        .append(" (session ").append(c != null ? c.getSessionId() : "?").append(")")
                        .append(c != null ? ", since " + formatAge(c.getAcquiredAt()) : "")
                        .append(c != null ? ", lock_id " + c.getLockId() : "")
                        .append('\n');
            } else {
                sb.append("skipped   ").append(e.getKey()).append(" — ").append(r.getConflictMessage()).append('\n');
            }
        }
        if (batch.aborted()) {
            sb.append("\nBatch aborted (all-or-nothing): no locks were taken. Resolve the conflicts, "
                    + "retry, or pass allow_partial=true to lock the free files.");
        }
        String status = batch.aborted() ? "conflict"
                : batch.conflictCount() > 0 ? "partial" : "acquired";
        return ToolResult.success(status, sb.toString().stripTrailing(),
                Map.of("status", status,
                        "acquired", batch.acquiredCount(),
                        "conflicts", batch.conflictCount(),
                        "lockIds", lockIds));
    }

    private ToolResult executeReleaseEdits(JsonNode params, ToolContext context) {
        JsonNode lockIds = params.path("lock_ids");
        if (!lockIds.isArray() || lockIds.isEmpty()) {
            return ToolResult.error("lock_ids (non-empty array) is required for release_edits");
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode id : lockIds) {
            if (!id.asText("").isEmpty()) ids.add(id.asText());
        }
        Map<String, CoordinationStateManager.ReleaseResult> released =
                coordinator.releaseEditLocks(ids, lockOwner(params, context));
        long releasedCount = 0;
        List<String> retained = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, CoordinationStateManager.ReleaseResult> e : released.entrySet()) {
            CoordinationStateManager.ReleaseResult r = e.getValue();
            switch (r.status()) {
                case RELEASED -> {
                    releasedCount++;
                    sb.append("released  ").append(e.getKey());
                }
                case NOT_FOUND -> sb.append("not_found ").append(e.getKey());
                case NOT_OWNER -> {
                    retained.add(e.getKey());
                    sb.append("NOT_OWNER ").append(e.getKey()).append(" — ").append(r.message());
                }
                case FAILED -> {
                    retained.add(e.getKey());
                    sb.append("FAILED    ").append(e.getKey()).append(" — ").append(r.message());
                }
            }
            sb.append('\n');
        }
        String summary = sb.toString().stripTrailing()
                + "\n" + releasedCount + "/" + released.size() + " locks released";
        if (!retained.isEmpty()) {
            summary += "; " + retained.size() + " left in place (not yours, or coordinator busy)";
        }
        return ToolResult.success(retained.isEmpty() ? "released" : "partial", summary,
                Map.of("released", releasedCount, "requested", released.size(),
                        "retainedLockIds", retained));
    }

    private ToolResult executeQueryEdits(JsonNode params, ToolContext context)
            throws ToolExecutionException {
        String filterFile = params.path("file_path").asText(null);

        List<EditLockEntry> edits;
        if (filterFile != null && !filterFile.isEmpty()) {
            // Locks are keyed by absolute path; resolve relative filters the same way
            // register_edit does so query_edits file_path=X matches register_edit file_path=X.
            String absolute = context == null ? filterFile
                    : context.resolvePath(filterFile).toAbsolutePath().toString();
            edits = coordinator.queryEditsForFile(absolute);
        } else {
            edits = coordinator.queryEdits();
        }

        if (edits.isEmpty()) {
            return ToolResult.success("No active file edits");
        }

        // The lock id is printed in FULL (never truncated): it is what release_edit needs,
        // and it already embeds the owning session (and agent, for agent-scoped locks).
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-50s %-20s %-6s %-8s %s\n",
                "FILE", "AGENT", "TYPE", "AGE", "LOCK_ID"));
        sb.append("-".repeat(120)).append("\n");

        List<Map<String, Object>> locks = new ArrayList<>();
        for (EditLockEntry e : edits) {
            sb.append(String.format("%-50s %-20s %-6s %-8s %s\n",
                    StringUtils.truncate(e.getFilePath(), 50),
                    e.getAgentName(),
                    e.getEditType(),
                    formatAge(e.getAcquiredAt()),
                    e.getLockId()));
            Map<String, Object> lock = new LinkedHashMap<>();
            lock.put("lockId", e.getLockId());
            lock.put("filePath", e.getAbsolutePath());
            lock.put("agentName", e.getAgentName());
            lock.put("ownerAgent", e.getOwnerAgent());
            lock.put("sessionId", e.getSessionId());
            lock.put("editType", e.getEditType());
            locks.add(lock);
        }

        return ToolResult.success("edits", sb.toString(),
                Map.of("count", edits.size(), "locks", locks));
    }

    /**
     * Edit-lock owner for this call. A known native subagent identity on the context
     * wins (so register/release and the edit tools' conflict probes always agree);
     * otherwise the explicit {@code agent_name}; otherwise null = session-level.
     * Shared with the edit tools, which accept the same optional {@code agent_name}.
     */
    static String lockOwner(JsonNode params, ToolContext context) {
        String known = context == null ? null : context.getCoordinationAgent();
        if (known != null && !known.isBlank()) return known;
        String agentName = params == null ? "" : params.path("agent_name").asText("");
        return agentName.isBlank() ? null : agentName.trim();
    }

    /**
     * Pre-write guard of an edit-tool call (edit, write, edit_batch, edit_patch, patch),
     * dispatched by the coordinator's {@link EditEnforcement} mode:
     * <ul>
     *   <li>OFF — null, no coordination work at all;</li>
     *   <li>ADVISORY — as historically: an agent identity still gets the pre-write
     *       {@link CoordinationStateManager#guardAgentEdit}; a session-level caller gets
     *       null and the tools' post-write warnings stay advisory;</li>
     *   <li>ENFORCE — every caller is arbitrated BEFORE the write: agent identity via
     *       {@code guardAgentEdit}, session semantics via
     *       {@link CoordinationStateManager#guardSessionEdit} (live foreign locks refuse;
     *       the session's lock is auto-acquired on the target).</li>
     * </ul>
     * Must run after every validation, permission prompt and read check, immediately
     * BEFORE the write.
     *
     * @return null when the write may proceed with no further coordination outcome;
     *         otherwise the guard outcome for the caller to interpret (busy -> fail the
     *         whole call; CONFLICT paths -> refuse those files)
     */
    static AgentEditGuard guardEdit(CoordinationStateManager coordinator, String agent,
                                    Collection<Path> paths) {
        if (coordinator == null) return null;
        switch (coordinator.getEditEnforcement()) {
            case OFF:
                return null;
            case ADVISORY:
                if (agent == null) return null;
                break;
            case ENFORCE:
                break;
        }
        List<String> absolute = new ArrayList<>();
        for (Path path : paths) absolute.add(path.toAbsolutePath().toString());
        return agent != null
                ? coordinator.guardAgentEdit(agent, absolute)
                : coordinator.guardSessionEdit(absolute);
    }

    /**
     * Single-file {@link #guardEdit}: the error that must be returned INSTEAD of writing
     * {@code path} (busy coordinator, or the file is held by another live owner — including
     * one that reclaimed this agent's expired lock), or null when the write may proceed.
     */
    static String guardEditError(CoordinationStateManager coordinator, String agent, Path path) {
        AgentEditGuard guard = guardEdit(coordinator, agent, List.of(path));
        if (guard == null) return null;
        if (guard.isBusy()) return guard.busyMessage();
        return guard.conflictMessage(path.toAbsolutePath().toString());
    }

    /**
     * True when this coordinator's mode makes the tools' post-write lock warnings
     * meaningful: {@link EditEnforcement#ADVISORY} only. In ENFORCE the same warning text
     * was already a pre-write refusal (and a free file is now auto-locked), so appending
     * "coordinate before further edits" after a successful write would be noise; in OFF
     * there is no coordinator ledger to consult.
     */
    static boolean advisoryWarningsApply(CoordinationStateManager coordinator) {
        return coordinator != null
                && coordinator.getEditEnforcement() == EditEnforcement.ADVISORY;
    }

    /** The optional {@code agent_name} property every edit tool's schema carries. */
    static void addEditAgentNameProperty(ObjectNode props) {
        props.putObject("agent_name").put("type", "string")
                .put("description", "Optional: your edit_coordinator agent_name (subagents sharing one "
                        + "MCP session). Renews your edit-lock lease and verifies your locks before "
                        + "writing: a file held by another agent (including one that reclaimed your "
                        + "expired lock) is refused with CONFLICT and left untouched.");
    }

    /**
     * Release every edit lock an ended in-process subagent holds, through the coordinator
     * behind {@code registry}'s edit_coordinator tool. Called by the subagent runners when a
     * subagent's run ends (completion, failure or cancel).
     *
     * @return number of locks released; 0 when the registry has no coordinator
     */
    public static int releaseAgentLocks(ToolRegistry registry, String agentName) {
        if (registry == null || agentName == null || agentName.isBlank()) return 0;
        CoordinationStateManager coordinator = coordinatorOf(registry);
        return coordinator != null ? coordinator.releaseAgentLocks(agentName) : 0;
    }

    /** Display label: the explicit agent_name when given, else the owner identity. */
    private static String lockLabel(JsonNode params, String owner) {
        String agentName = params.path("agent_name").asText("");
        return agentName.isBlank() ? owner : agentName.trim();
    }

    private static String ownerSuffix(String owner) {
        String key = CoordinationStateManager.ownerAgentKey(owner);
        return key == null
                ? " (session-level: no agent_name, shared by every caller in this session)"
                : " (owned by agent '" + key + "' in this session)";
    }

    private ToolResult executeQueryProcesses() {
        List<ProcessCoordEntry> processes = coordinator.queryProcesses();

        if (processes.isEmpty()) {
            return ToolResult.success("No active processes across agents");
        }

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-10s %-15s %-10s %-30s %-10s %s\n",
                "PROC_ID", "AGENT", "SESSION", "COMMAND", "STATE", "DURATION"));
        sb.append("-".repeat(110)).append("\n");

        for (ProcessCoordEntry p : processes) {
            sb.append(String.format("%-10s %-15s %-10s %-30s %-10s %s\n",
                    p.getProcessId(),
                    p.getAgentName(),
                    StringUtils.truncate(p.getSessionId(), 10),
                    StringUtils.truncate(p.getCommand(), 30),
                    p.getState(),
                    FormatUtils.formatDuration(p.getDuration()) + " resource=" + ResourcePolicy.processClass(coordinator.getProjectRoot(), p)));
        }

        return ToolResult.success("processes", sb.toString(),
                Map.of("count", processes.size()));
    }

    /**
     * Wake this agent when a file's edit lock is released (explicitly, by lease expiry,
     * or by dead-holder eviction). One-shot: the wake-up ends the monitor. A freed file is
     * advisory, not a reservation — re-run query_edits, then register_edit.
     */
    private ToolResult executeMonitorEdit(JsonNode params, ToolContext context)
            throws ToolExecutionException {
        String lockId = params.path("lock_id").asText("");
        String filePath = params.path("file_path").asText("");
        if (lockId.isBlank() && filePath.isBlank()) {
            return ToolResult.error("lock_id or file_path is required for monitor_edit");
        }
        String absolutePath = null;
        if (!filePath.isBlank()) {
            if (context == null) {
                return ToolResult.error("file_path requires a tool context (pass lock_id instead)");
            }
            absolutePath = context.resolvePath(filePath).toAbsolutePath().toString();
        }
        String session = context == null || context.getSessionId() == null
                ? coordinator.getSessionId() : context.getSessionId();
        String message = params.path("monitor_message").asText("");
        EditLockMonitorRegistry monitors = coordinator.editLockMonitors();
        try {
            EditLockMonitorRegistry.Snapshot monitor =
                    monitors.watch(session, lockId.isBlank() ? null : lockId, absolutePath, message);
            String guidance = switch (monitor.state()) {
                case WAITING -> "This agent will be woken when the lock is released, expires, "
                        + "or its holder dies." + (monitor.wakeSupported()
                        ? ""
                        : "\nExternal MCP client: re-run query_edit_monitors (or monitor_edit, "
                          + "which is idempotent) instead of ending the turn expecting an "
                          + "unsolicited wake-up.");
                case RELEASED -> "The lock is already gone — no monitor was installed.";
                case CANCELLED -> "No monitor was installed.";
                default -> "";
            };
            String detail = "Watched " + (absolutePath != null ? absolutePath
                    : "lock " + lockId) + ": " + monitor.reason() + "\n" + guidance
                    + (message.isBlank() ? "" : "\nWake-up instructions: " + message);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("editMonitorId", monitor.monitorId());
            metadata.put("state", monitor.state().name());
            metadata.put("wakeSupported", monitor.wakeSupported());
            return ToolResult.success("edit lock monitor " + monitor.state(), detail, metadata);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return ToolResult.error(failure.getMessage());
        }
    }

    private ToolResult executeUnmonitorEdit(JsonNode params, ToolContext context) {
        String monitorId = params.path("monitor_id").asText("");
        if (monitorId.isBlank()) {
            return ToolResult.error("monitor_id is required for unmonitor_edit");
        }
        String session = context == null || context.getSessionId() == null
                ? coordinator.getSessionId() : context.getSessionId();
        try {
            coordinator.editLockMonitors().cancel(session, monitorId);
            return ToolResult.success("unmonitored " + monitorId,
                    "Cancelled edit-lock monitor " + monitorId + "; no wake-up will be delivered.",
                    Map.of("editMonitorId", monitorId));
        } catch (IllegalArgumentException missing) {
            return ToolResult.error("No edit-lock monitor " + monitorId
                    + " in this tool session");
        }
    }

    private ToolResult executeQueryEditMonitors(JsonNode params, ToolContext context) {
        String session = context == null || context.getSessionId() == null
                ? coordinator.getSessionId() : context.getSessionId();
        List<EditLockMonitorRegistry.Snapshot> monitors =
                coordinator.editLockMonitors().list(session);
        if (monitors.isEmpty()) {
            return ToolResult.success("No active edit-lock monitors");
        }
        StringBuilder sb = new StringBuilder();
        for (EditLockMonitorRegistry.Snapshot monitor : monitors) {
            sb.append(monitor.monitorId())
                    .append(" · ").append(monitor.state())
                    .append(" · ").append(monitor.filePath() != null
                            ? monitor.filePath() : "lock " + monitor.lockId());
            if (!monitor.message().isBlank()) {
                sb.append("\n  -> ").append(monitor.message());
            }
            sb.append("\n");
        }
        return ToolResult.success("edit lock monitors", sb.toString().stripTrailing(),
                Map.of("count", monitors.size(), "monitors", monitors));
    }

    private ToolResult executeRegisterAgent(JsonNode params, ToolContext context) {
        String task = params.path("task").asText("");
        if (task.isEmpty()) {
            return ToolResult.error("task is required for register_agent");
        }

        String agentName = params.path("agent_name").asText("unknown");
        String parentSessionId = params.path("parent_session_id").asText("");
        if (parentSessionId.isBlank()) {
            parentSessionId = SessionEnvironment.get("KOMPILE_PARENT_SESSION_ID");
        }
        if (parentSessionId != null && parentSessionId.isBlank()) parentSessionId = null;
        String toolSessionId = params.path("tool_session_id").asText("");
        if (toolSessionId.isBlank() && context != null) {
            toolSessionId = context.getSessionId();
        }
        String roleName = params.path("role_name").asText("");
        if (roleName.isBlank() && context != null && context.getAgent() != null) {
            roleName = context.getAgent().getRoleName();
            if (roleName == null || roleName.isBlank()) {
                roleName = context.getAgent().getName();
            }
        }
        int depth = 0;
        String depthEnv = SessionEnvironment.get("KOMPILE_SUBAGENT_DEPTH");
        if (depthEnv != null) {
            try { depth = Integer.parseInt(depthEnv); } catch (NumberFormatException ignored) {}
        }

        coordinator.registerAgent(task, parentSessionId, agentName, depth,
                ProcessHandle.current().pid(), toolSessionId, roleName);

        return ToolResult.success("registered",
                "Agent registered: " + agentName + " — " + task,
                Map.of("sessionId", coordinator.getSessionId()));
    }

    private ToolResult executeQueryAgents(JsonNode params) {
        boolean includeStale = params.path("include_stale").asBoolean(false);
        List<AgentEntry> agents = coordinator.queryAgents(includeStale);

        if (agents.isEmpty()) {
            return ToolResult.success("No active agents");
        }

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-25s %-10s %-7s %-5s %-40s %s\n",
                "SESSION", "AGENT", "TYPE", "DEPTH", "TASK", "RUNNING"));
        sb.append("-".repeat(110)).append("\n");

        for (AgentEntry a : agents) {
            sb.append(String.format("%-25s %-10s %-7s %-5d %-40s %s\n",
                    StringUtils.truncate(a.getSessionId(), 25),
                    a.getAgentName(),
                    a.getAgentType(),
                    a.getDepth(),
                    StringUtils.truncate(a.getTask(), 40),
                    formatAge(a.getStartedAt())));
        }

        return ToolResult.success("agents", sb.toString(),
                Map.of("count", agents.size()));
    }

    /**
     * The mailbox identity of this call: an in-process subagent's own id (its runner binds it
     * as the coordination agent), else this session. A subagent shares its host's coordinator
     * but never its mailbox, so it can neither read nor acknowledge mail meant for its parent,
     * and what it sends carries its own id so replies come back to it.
     */
    public static String mailboxOf(CoordinationStateManager coordinator, ToolContext context) {
        String agent = context == null ? null : context.getCoordinationAgent();
        return agent != null && !agent.isBlank() ? agent : coordinator.getSessionId();
    }

    /**
     * The id mail sent by this call is signed with: a subagent's own id, else the session's
     * mail identity — the bridged chat a tool host serves, so the reply reaches the chat
     * instead of this host's per-launch mailbox.
     */
    static String senderOf(CoordinationStateManager coordinator, ToolContext context) {
        String mailbox = mailboxOf(coordinator, context);
        return mailbox.equals(coordinator.getSessionId()) ? coordinator.mailIdentity() : mailbox;
    }

    /** The coordinator behind {@code registry}'s edit_coordinator tool, or null. */
    public static CoordinationStateManager coordinatorOf(ToolRegistry registry) {
        return registry != null && registry.get("edit_coordinator") instanceof EditCoordinatorTool tool
                ? tool.coordinator : null;
    }

    private ToolResult executeSendMessage(JsonNode params, ToolContext context) {
        String targetSessionId = params.path("target_session_id").asText("");
        String message = params.path("message").asText("");
        if (targetSessionId.isBlank() || message.isBlank()) {
            return ToolResult.error("target_session_id and message are required for send_message");
        }
        String kind = params.path("message_kind").asText("message");
        String replyTo = params.path("reply_to").asText(null);
        // Replies are opt-in: an obliged recipient pays a blocked-until-reply turn and its
        // sender a 10-minute no-reply wake, so plain mail carries no obligation unless the
        // sender asks for one.
        boolean expectReply = params.path("expect_reply").asBoolean(false);
        String peer = params.path("peer").asText("").trim();
        Optional<PeerAgentAddress.Parsed> peerAddress = PeerAgentAddress.parse(targetSessionId);
        if (!peer.isEmpty() || peerAddress.isPresent()) {
            if (peerAddress.isPresent() && !peer.isEmpty() && !peer.equals(peerAddress.get().peer())) {
                return ToolResult.error("target_session_id names peer '" + peerAddress.get().peer()
                        + "' but peer='" + peer + "' was given; pass one of them");
            }
            return sendToPeer(peerAddress.map(PeerAgentAddress.Parsed::peer).orElse(peer),
                    peerAddress.map(PeerAgentAddress.Parsed::sessionId).orElse(targetSessionId.trim()),
                    message, replyTo, expectReply, context);
        }
        try {
            // Listings print truncated ids, and a tool host cannot interrupt its own model: the
            // coordinator resolves the id to the one active session it names, then to the mailbox
            // that session is read from, and keeps retrying until it is acknowledged.
            CoordinationMessage delivered = coordinator.sendTrackedMessageAs(
                    senderOf(coordinator, context), targetSessionId, kind, message, replyTo, expectReply);
            String mailbox = delivered.getTargetSessionId();
            boolean targetActive = coordinator.queryAgents().stream()
                    .anyMatch(agent -> mailbox.equals(agent.getSessionId()));
            return ToolResult.success("message queued",
                    "Message " + delivered.getMessageId() + " queued for " + mailbox
                            + (mailbox.equals(targetSessionId.trim()) ? ""
                            : " (resolved from " + targetSessionId.trim() + ")")
                            + ". Delivery is durable; a running chat bridge hands it to the"
                            + " recipient's model, and a recipient's tool calls are refused until it"
                            + " reads and acknowledges it. Unacknowledged, it is retried "
                            + "3 times and you are woken if it never arrives."
                            + (delivered.requiresReply()
                              ? " The recipient must answer it (reply_to=" + delivered.getMessageId()
                                + "); you are woken if no reply comes within 10 minutes."
                              : " No reply was requested.")
                            + " Check it with action='message_status', message_id='"
                            + delivered.getMessageId() + "'."
                            + (targetActive ? "" : " WARNING: no active session is registered as "
                              + mailbox + " right now — it may have closed or never"
                              + " registered; consider broadcast_message instead."),
                    Map.of("messageId", delivered.getMessageId(),
                            "targetSessionId", delivered.getTargetSessionId(),
                            "kind", delivered.getKind(),
                            "expectReply", delivered.requiresReply(),
                            "targetActive", targetActive));
        } catch (Exception e) {
            return ToolResult.error("Could not queue coordination message: " + e.getMessage());
        }
    }

    /**
     * Relay a message to an agent on a paired peer host. It lands in that agent's coordination
     * mailbox signed with this mailbox's routable {@code peer__<us>__<mailbox>} address, so the
     * recipient answers with an ordinary send_message.
     */
    private ToolResult sendToPeer(String peer, String targetSessionId, String message, String replyTo,
                                  boolean expectReply, ToolContext context) {
        ObjectNode args = JsonUtils.standardMapper().createObjectNode()
                .put("action", "send").put("peer", peer)
                .put("targetSessionId", targetSessionId).put("message", message)
                .put("senderSessionId", senderOf(coordinator, context))
                .put("expectReply", expectReply);
        if (replyTo != null && !replyTo.isBlank()) args.put("replyTo", replyTo.trim());
        try {
            ObjectNode resp = peerService().execute(args);
            if (resp == null || !resp.path("ok").asBoolean(false)) {
                return ToolResult.error("Peer '" + peer + "' did not accept the message: "
                        + (resp == null ? "no response" : resp.path("error").asText(resp.toString())));
            }
            String remoteMailbox = resp.path("targetSessionId").asText(targetSessionId);
            boolean routable = resp.path("replyRoutable").asBoolean(false);
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("peer", peer);
            metadata.put("messageId", resp.path("messageId").asText(""));
            metadata.put("targetSessionId", PeerAgentAddress.format(peer, remoteMailbox) != null
                    ? PeerAgentAddress.format(peer, remoteMailbox) : remoteMailbox);
            metadata.put("expectReply", resp.path("expectReply").asBoolean(false));
            metadata.put("replyRoutable", routable);
            return ToolResult.success("message relayed to peer",
                    "Message " + resp.path("messageId").asText("") + " delivered to " + remoteMailbox
                            + " on peer '" + peer + "' over the encrypted peer link. Its host's chat bridge "
                            + "hands it to that agent's model, whose other tool calls are refused until it "
                            + "reads and acknowledges it."
                            + (resp.path("expectReply").asBoolean(false)
                              ? " The recipient must answer it; the reply arrives in your mailbox." : "")
                            + (routable ? ""
                              : " WARNING: that host has no pairing back to this one, so its agent cannot "
                                + "reply until it pairs (kompile peer add on that host)."),
                    metadata);
        } catch (Exception e) {
            String reason = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            return ToolResult.error("Could not relay the message to peer '" + peer + "': " + reason);
        }
    }

    /** List agents on one paired peer host, or every outbound-reachable one for peer=all. */
    private ToolResult executeQueryPeerAgents(JsonNode params) {
        String requested = params.path("peer").asText("").trim();
        List<String> peers = new ArrayList<>();
        if ("all".equalsIgnoreCase(requested)) {
            try {
                Path home = peerHome != null ? peerHome : KompileHome.homeDirectory().toPath();
                SyncPeerStore store = new SyncPeerStore(home);
                for (String name : store.listPeers()) {
                    ObjectNode record = store.loadPeer(name).orElse(null);
                    if (record != null && !record.path("inboundOnly").asBoolean(false)
                            && record.path("address").asText("").startsWith("tls://")) {
                        peers.add(name);
                    }
                }
            } catch (IOException e) {
                return ToolResult.error("Could not read paired peers: " + e.getMessage());
            }
            if (peers.isEmpty()) return ToolResult.success("No paired peers reachable outbound");
        } else {
            peers.add(requested);
        }
        PeerService service = peerService();
        StringBuilder sb = new StringBuilder();
        List<String> errors = new ArrayList<>();
        int count = 0;
        for (String peer : peers) {
            try {
                ObjectNode resp = service.execute(JsonUtils.standardMapper().createObjectNode()
                        .put("action", "agents").put("peer", peer));
                for (JsonNode agent : resp.path("agents")) {
                    String session = agent.path("sessionId").asText("");
                    String address = PeerAgentAddress.format(peer, session);
                    sb.append(String.format("%-60s %-12s %s%n",
                            address != null ? address : peer + ":" + session + " (not addressable)",
                            agent.path("agentName").asText(""),
                            StringUtils.truncate(agent.path("task").asText(""), 60)));
                    count++;
                }
            } catch (Exception e) {
                errors.add(peer + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }
        if (!errors.isEmpty()) sb.append("\nUnreachable: ").append(String.join("; ", errors)).append('\n');
        String header = count == 0 ? "No active agents on " + String.join(", ", peers) + "\n"
                : "Agents on paired peers (send_message target_session_id=<address>):\n";
        return ToolResult.success("peer agents", (header + sb).stripTrailing(),
                Map.of("count", count, "peers", peers, "errors", errors));
    }

    private ToolResult executeMessageStatus(JsonNode params) {
        String requested = params.path("message_id").asText("").trim();
        if (requested.isEmpty()) {
            return ToolResult.error("message_id is required for message_status");
        }
        CoordinationStateManager.MessageReceipt receipt;
        try {
            receipt = coordinator.messageStatus(requested);
        } catch (IllegalArgumentException e) {
            return ToolResult.error("Invalid message_id: " + e.getMessage());
        }
        // A shortened id resolves to the full one; name that in the reply.
        String messageId = receipt.messageId();
        String detail = switch (receipt.state()) {
            case PENDING -> "Message " + messageId + " is still in " + receipt.targetSessionId()
                    + "'s mailbox (sent " + receipt.sentAt() + "); its host has not taken it yet.";
            case ACKNOWLEDGED -> "Message " + messageId + " was taken by " + receipt.targetSessionId()
                    + " at " + receipt.ackedAt()
                    + (receipt.latencyMs() == null ? "" : " (" + receipt.latencyMs() + " ms after it was sent)")
                    + ". A chat's host holds it for the model, so this does not show the model has acted on it.";
            case EXPIRED -> "Message " + messageId + " expired unread in " + receipt.targetSessionId()
                    + "'s mailbox (sent " + receipt.sentAt() + "); nobody took it within 24 hours.";
            case UNKNOWN -> "No record of message " + messageId + ": it was settled before last month"
                    + " or was never sent in this project.";
        };
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("messageId", messageId);
        metadata.put("state", receipt.state().name());
        if (receipt.targetSessionId() != null) metadata.put("targetSessionId", receipt.targetSessionId());
        if (receipt.ackedAt() != null) metadata.put("ackedAt", receipt.ackedAt().toString());
        if (receipt.latencyMs() != null) metadata.put("latencyMs", receipt.latencyMs());
        return ToolResult.success("message " + receipt.state().name().toLowerCase(Locale.ROOT), detail, metadata);
    }

    private ToolResult executeAckAll(ToolContext context) {
        int acknowledged = coordinator.acknowledgeAllMessages(mailboxOf(coordinator, context));
        return ToolResult.success("mailbox acknowledged",
                acknowledged == 0
                        ? "Mailbox already empty"
                        : "Acknowledged " + acknowledged + " pending message(s)",
                Map.of("count", acknowledged));
    }

    private ToolResult executeBroadcastMessage(JsonNode params, ToolContext context) {
        String message = params.path("message").asText("");
        if (message.isBlank()) {
            return ToolResult.error("message is required for broadcast_message");
        }
        String replyTo = params.path("reply_to").asText(null);
        // Cheap mode: informational mail is shown and acknowledged without queueing a model
        // turn, so peers the broadcast is not meant for never pay for it. Every other case
        // keeps the historic delivery: queued into each recipient like a user message.
        boolean requiresAck = params.path("requires_ack").asBoolean(true);
        String kind = params.path("message_kind").asText(
                requiresAck ? "notice" : CoordinationMessage.BROADCAST_INFO_KIND);
        String topic = params.path("topic").asText("").trim();
        boolean informational = CoordinationMessage.BROADCAST_INFO_KIND.equals(kind);
        List<CoordinationMessage> delivered = topic.isEmpty()
                ? coordinator.broadcastMessageAs(senderOf(coordinator, context), kind, message, replyTo)
                : coordinator.broadcastToTopic(senderOf(coordinator, context), topic, kind, message, replyTo);
        String summary = topic.isEmpty()
                ? "Broadcast queued for " + delivered.size() + " active peer(s). "
                : "Broadcast on topic '" + topic + "' queued for " + delivered.size()
                        + " subscribed peer(s)" + (delivered.isEmpty()
                        ? " — nobody active is subscribed yet; they subscribe with subscribe_topics"
                        : "") + ". ";
        return ToolResult.success("message broadcast",
                summary + (informational
                        ? "Delivered as informational mail: shown and acknowledged without a model turn."
                        : "Delivery is durable but does not interrupt externally owned turns."),
                Map.of("delivered", delivered.size(), "kind", kind,
                        "topic", topic,
                        "informational", informational,
                        "messageIds", delivered.stream()
                                .map(CoordinationMessage::getMessageId).toList()));
    }

    private ToolResult executeSubscribeTopics(JsonNode params, ToolContext context) {
        JsonNode topicsNode = params.path("topics");
        if (topicsNode.isMissingNode() || topicsNode.isNull()) {
            return ToolResult.error("topics is required for subscribe_topics "
                    + "(a JSON array of topic names; an empty array unsubscribes all)");
        }
        List<String> requested = new ArrayList<>();
        if (topicsNode.isArray()) {
            topicsNode.forEach(topic -> {
                if (topic.isTextual() && !topic.asText().isBlank()) {
                    requested.add(topic.asText().trim());
                }
            });
        } else if (topicsNode.isTextual() && !topicsNode.asText().isBlank()) {
            requested.add(topicsNode.asText().trim());
        } else if (!topicsNode.isEmpty()) {
            return ToolResult.error("topics must be an array of topic names");
        }
        try {
            List<String> subscribed = coordinator.subscribeTopics(
                    mailboxOf(coordinator, context), requested);
            return ToolResult.success("subscriptions updated",
                    subscribed.isEmpty()
                            ? "All broadcast topic subscriptions cleared; only topic-less broadcasts "
                            + "and direct mail reach this mailbox."
                            : "Subscribed to " + subscribed.size() + " topic(s): "
                            + String.join(", ", subscribed)
                            + ". Only broadcast_message calls with topic=<one of these> reach this "
                            + "mailbox now.",
                    Map.of("topics", subscribed));
        } catch (Exception e) {
            return ToolResult.error("Could not update broadcast subscriptions: " + e.getMessage());
        }
    }

    private ToolResult executeReadMessages(JsonNode params, ToolContext context) {
        int maxResults = params.path("max_results").asInt(20);
        boolean ack = params.path("ack").asBoolean(false);
        boolean preview = params.path("preview").asBoolean(false);
        String mailbox = mailboxOf(coordinator, context);
        List<CoordinationMessage> messages = coordinator.readMessages(mailbox, maxResults);
        List<OwedReply> owed = coordinator.owedReplies(mailbox);
        if (messages.isEmpty() && owed.isEmpty()) {
            return ToolResult.success("No pending coordination messages");
        }
        int acknowledged = 0;
        if (ack) {
            for (CoordinationMessage message : messages) {
                try {
                    if (coordinator.acknowledgeMessage(mailbox, message.getMessageId())) {
                        acknowledged++;
                    }
                } catch (IllegalArgumentException vanished) {
                    // already acknowledged or expired elsewhere; the listing still shows what was read
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!messages.isEmpty()) {
            sb.append("Pending coordination messages (acknowledge after processing; answer each one marked")
                    .append(" REPLY EXPECTED with send_message target_session_id=<from> reply_to=<id>):\n\n");
        }
        for (CoordinationMessage message : messages) {
            sb.append("  ").append(message.getMessageId())
                    .append("  from=").append(message.getSenderSessionId())
                    .append("  kind=").append(message.getKind())
                    .append("  sent=").append(message.getSentAt())
                    .append(message.requiresReply() ? "  REPLY EXPECTED" : "").append("\n");
            if (message.getReplyTo() != null) {
                sb.append("    reply_to: ").append(message.getReplyTo()).append("\n");
            }
            sb.append("    ").append(body(message, preview).replace("\n", "\n    ")).append("\n\n");
        }
        if (!owed.isEmpty()) {
            sb.append("Acknowledged but not answered yet (your tool calls stay refused until you reply):\n\n");
            for (OwedReply reply : owed) {
                sb.append("  ").append(reply.messageId())
                        .append("  from=").append(reply.senderSessionId())
                        .append("  kind=").append(reply.kind()).append("\n")
                        .append("    ").append(reply.excerpt() == null ? "" : reply.excerpt().replace("\n", "\n    "))
                        .append("\n\n");
            }
        }
        return ToolResult.success("coordination messages", sb.toString().stripTrailing(),
                Map.of("count", messages.size(), "owedReplies", owed.size(),
                        "acknowledged", acknowledged));
    }

    /** preview=true triages with the first line only, at most 120 characters. */
    private static String body(CoordinationMessage message, boolean preview) {
        String text = message.getMessage() == null ? "" : message.getMessage();
        if (!preview) return text;
        int newline = text.indexOf('\n');
        String firstLine = newline >= 0 ? text.substring(0, newline) : text;
        return firstLine.length() > 120 ? firstLine.substring(0, 117) + "..." : firstLine;
    }

    private ToolResult executeAckMessage(JsonNode params, ToolContext context) {
        String messageId = params.path("message_id").asText("");
        if (messageId.isBlank()) {
            return ToolResult.error("message_id is required for ack_message");
        }
        boolean acknowledged;
        try {
            acknowledged = coordinator.acknowledgeMessage(mailboxOf(coordinator, context), messageId);
        } catch (IllegalArgumentException e) {
            return ToolResult.error("Invalid message_id: " + e.getMessage());
        }
        return acknowledged
                ? ToolResult.success("message acknowledged", "Removed message " + messageId)
                : ToolResult.error("Message not found in this session's mailbox: " + messageId);
    }

    /** Used by the workflow gate only for a real, host-deliverable resource pause. */
    public boolean canPauseForActivity(String session, String waitId) {
        try {
            ActivityWaitRegistry.Snapshot wait = coordinator.activityWaits().get(session, waitId);
            return wait.wakeSupported() && (wait.state() == ActivityWaitRegistry.State.WAITING
                    || wait.state() == ActivityWaitRegistry.State.READY
                    || wait.state() == ActivityWaitRegistry.State.EXPIRED);
        } catch (IllegalArgumentException missing) {
            return false;
        }
    }

    private ToolResult executeActivityWait(String action, JsonNode params, ToolContext context) {
        String session = context == null || context.getSessionId() == null
                ? coordinator.getSessionId() : context.getSessionId();
        ActivityWaitRegistry waits = coordinator.activityWaits();
        try {
            if ("query_activity_waits".equals(action)) {
                List<ActivityWaitRegistry.Snapshot> snapshots = waits.list(session);
                return ToolResult.success("resource watches", snapshots.toString(),
                        Map.of("waits", snapshots, "count", snapshots.size()));
            }
            ActivityWaitRegistry.Snapshot wait;
            if ("watch_activity".equals(action)) {
                if (context != null && context.isAborted()) return ToolResult.error("Resource watch cancelled");
                if (params.has("tool_name")) {
                    if (!params.path("tool_arguments").isObject()) return ToolResult.error("tool_arguments must be an object");
                    wait = new HighMemoryToolCallGuard(coordinator).watchToolCall(
                            params.path("tool_name").asText(), params.get("tool_arguments"), context);
                } else {
                    wait = new HighMemoryToolCallGuard(coordinator).watch(
                            params.path("activity_kind").asText("build"),
                            params.path("description").asText("blocked high-memory work"), context);
                }
            } else {
                String id = params.path("wait_id").asText("");
                if (id.isBlank()) return ToolResult.error("wait_id is required for " + action);
                if ("cancel_activity_wait".equals(action)) {
                    wait = waits.cancel(session, id);
                } else {
                    int seconds = params.path("timeout_seconds").asInt(25);
                    if (seconds < 1 || seconds > 300) return ToolResult.error("timeout_seconds must be 1..300");
                    wait = waits.await(session, id, seconds * 1_000L,
                            () -> context != null && context.isAborted());
                }
            }
            String guidance = wait.state() == ActivityWaitRegistry.State.WAITING
                    ? (wait.wakeSupported() ? "\nYou may pause; this host will wake the agent."
                    : "\nCall wait_for_activity with this wait_id; repeat on WAITING. "
                      + "Do not end the external model turn expecting an unsolicited wake-up.") : "";
            return ToolResult.success("resource watch " + wait.state(), wait.notification() + guidance,
                    Map.of("resourceWaitId", wait.waitId(), "state", wait.state().name(),
                            "ready", wait.state() == ActivityWaitRegistry.State.READY,
                            "wakeSupported", wait.wakeSupported()));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return ToolResult.error(failure.getMessage());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Resource wait interrupted and cancelled; no work started");
        }
    }

    private ToolResult executePreflightActivity(JsonNode params, ToolContext context) {
        if (params.has("tool_name")) {
            if (!params.path("tool_arguments").isObject()) return ToolResult.error("tool_arguments must be an object");
            return new HighMemoryToolCallGuard(coordinator).inspectToolCall(
                    params.path("tool_name").asText(), params.get("tool_arguments"), context);
        }
        String kind = params.path("activity_kind").asText("build");
        String description = params.path("description").asText("manual high-memory preflight");
        return new HighMemoryToolCallGuard(coordinator).inspect(kind, description, context);
    }

    private ToolResult executeQueryActivities() {
        List<CoordinationActivity> activities = coordinator.queryHighMemoryActivities();
        List<SystemActivityCoordinator.Waiter> waiters = coordinator.queryHighMemoryWaiters();
        if (activities.isEmpty() && waiters.isEmpty()) {
            return ToolResult.success("No active high-memory activities");
        }
        Instant now = Instant.now();
        StringBuilder output = new StringBuilder("System-wide high-memory activities:\n");
        if (activities.isEmpty()) output.append("  (lane is free)\n");
        List<Map<String, Object>> holders = new ArrayList<>();
        for (CoordinationActivity activity : activities) {
            Long rssMb = treeRssMb(activity);
            output.append("  - ").append(activity.getActivityId())
                    .append(" ").append(activity.getKind())
                    .append(" by ").append(firstNonBlank(activity.getAgentName(), activity.getSessionId()))
                    .append(" via ").append(activity.getToolName())
                    .append(" — ").append(activity.getDescription())
                    .append(holderDetail(activity, rssMb, now)).append('\n');
            holders.add(holderMetadata(activity, rssMb, now));
        }
        Map<String, Object> budget = new LinkedHashMap<>();
        try {
            ResourceBudget total = ResourcePolicy.budget(coordinator.getProjectRoot());
            output.append(budgetLine(total, activities)).append('\n');
            budget.putAll(budgetMetadata(total, activities));
        } catch (Exception unavailable) {
            String message = firstNonBlank(unavailable.getMessage(), unavailable.getClass().getSimpleName());
            output.append("budget: unavailable (").append(message).append(")\n");
            budget.put("available", false);
            budget.put("error", message);
        }
        if (!waiters.isEmpty()) output.append("Waiting for the lane, in order:\n");
        for (int position = 0; position < waiters.size(); position++) {
            SystemActivityCoordinator.Waiter waiter = waiters.get(position);
            output.append("  ").append(position + 1).append(". ").append(waiter.sessionId())
                    .append(" ").append(waiter.kind())
                    .append(" in ").append(waiter.projectRoot())
                    .append(" since ").append(waiter.queuedAt())
                    .append(" — ").append(waiter.description())
                    .append(waiterDetail(waiter, now)).append('\n');
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("count", activities.size());
        metadata.put("waiting", waiters.size());
        metadata.put("budget", budget);
        metadata.put("holders", holders);
        return ToolResult.success("high-memory activities", output.toString().stripTrailing(), metadata);
    }

    /** Measured RSS of the holder's process tree in MB, or null when it has no live process. */
    private static Long treeRssMb(CoordinationActivity activity) {
        if (activity.getProcessPid() <= 0) return null;
        return ProcessHandle.of(activity.getProcessPid()).map(LocalSubprocessWatchdog::treeRssMb).orElse(null);
    }

    private static long minutesSince(Instant then, Instant now) {
        return Math.max(0, Duration.between(then, now).toMinutes());
    }

    private static String lanesText(List<String> lanes) {
        return lanes.isEmpty() ? "none" : String.join(",", lanes);
    }

    private static String holderDetail(CoordinationActivity activity, Long rssMb, Instant now) {
        StringBuilder detail = new StringBuilder(" [lanes ").append(lanesText(activity.getLanes()));
        if (activity.getWeights() != null) detail.append("; ").append(activity.getWeights().describe());
        if (rssMb != null) detail.append("; tree RSS ").append(rssMb).append(" MB");
        if (activity.getStartedAt() != null) {
            detail.append("; age ").append(minutesSince(activity.getStartedAt(), now)).append(" min");
        }
        return detail.append(']').toString();
    }

    private static String waiterDetail(SystemActivityCoordinator.Waiter waiter, Instant now) {
        StringBuilder detail = new StringBuilder(" [lanes ").append(lanesText(waiter.lanes()));
        if (!waiter.weights().isNone()) detail.append("; ").append(waiter.weights().describe());
        return detail.append("; waiting ").append(minutesSince(waiter.queuedAt(), now)).append(" min]").toString();
    }

    private static Map<String, Object> holderMetadata(CoordinationActivity activity, Long rssMb, Instant now) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("activityId", activity.getActivityId());
        entry.put("lanes", activity.getLanes());
        entry.put("weights", weightsMetadata(activity.getWeights()));
        entry.put("treeRssMb", rssMb);
        entry.put("ageMinutes", activity.getStartedAt() == null ? null : minutesSince(activity.getStartedAt(), now));
        return entry;
    }

    private static Map<String, Object> weightsMetadata(ResourceWeights weights) {
        if (weights == null) return null;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("cores", weights.cores());
        entry.put("ramGb", weights.ramGb());
        entry.put("gpuDevice", weights.gpuDevice());
        entry.put("gpuMemGb", weights.gpuMemGb());
        entry.put("gpuExclusive", weights.gpuExclusive());
        return entry;
    }

    /** Declared weights of the holders, summed by {@code amount}; holders without weights count nothing. */
    private static double used(List<CoordinationActivity> activities, ToDoubleFunction<ResourceWeights> amount) {
        double used = 0;
        for (CoordinationActivity activity : activities) {
            if (activity.getWeights() != null) used += amount.applyAsDouble(activity.getWeights());
        }
        return used;
    }

    private static double gpuUse(ResourceWeights weights, String device) {
        return device.equals(weights.gpuDevice()) ? weights.gpuMemGb() : 0;
    }

    private static String budgetLine(ResourceBudget total, List<CoordinationActivity> activities) {
        StringBuilder line = new StringBuilder("budget: cores ")
                .append(number(used(activities, ResourceWeights::cores))).append('/').append(number(total.cores()))
                .append(", ram ").append(number(used(activities, ResourceWeights::ramGb))).append('/')
                .append(number(total.ramGb())).append(" GB");
        for (ResourceBudget.Gpu gpu : total.gpus()) {
            line.append(", gpu").append(gpu.device()).append(' ')
                    .append(number(used(activities, weights -> gpuUse(weights, gpu.device())))).append('/')
                    .append(number(gpu.memGb())).append(" GB");
        }
        return line.toString();
    }

    private static Map<String, Object> budgetMetadata(ResourceBudget total, List<CoordinationActivity> activities) {
        Map<String, Object> budget = new LinkedHashMap<>();
        budget.put("available", true);
        budget.put("cores", usage(used(activities, ResourceWeights::cores), total.cores()));
        budget.put("ramGb", usage(used(activities, ResourceWeights::ramGb), total.ramGb()));
        List<Map<String, Object>> gpus = new ArrayList<>();
        for (ResourceBudget.Gpu gpu : total.gpus()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("device", gpu.device());
            entry.putAll(usage(used(activities, weights -> gpuUse(weights, gpu.device())), gpu.memGb()));
            gpus.add(entry);
        }
        budget.put("gpus", gpus);
        return budget;
    }

    private static Map<String, Object> usage(double used, double total) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("used", used);
        entry.put("total", total);
        return entry;
    }

    private static String number(double value) {
        return value == Math.rint(value) ? Long.toString((long) value) : String.format(Locale.ROOT, "%.1f", value);
    }

    // ── Named locks ───────────────────────────────────────────────────────

    private ToolResult executeAcquireLock(JsonNode params, ToolContext context) {
        String name = params.path("lock_name").asText("");
        String owner = coordinator.lockOwnerSession();
        String label = lockOwner(params, context);
        String purpose = params.path("purpose").asText("");
        int waitSeconds = Math.max(0, Math.min(600, params.path("wait_seconds").asInt(0)));
        try {
            CoordinationLockManager locks = coordinator.namedLocks();
            CoordinationLockManager.Acquire result = locks.acquire(name, owner, label, purpose);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds);
            boolean waited = false;
            while (!result.held() && System.nanoTime() < deadline
                    && (context == null || !context.isAborted())) {
                waited = true;
                Thread.sleep(500);
                if (locks.holds(name, owner)) result = locks.acquire(name, owner, label, purpose);
            }
            // The queue moved while the call was held open: report the place as it is now.
            if (waited && !result.held()) result = locks.acquire(name, owner, label, purpose);
            return describeAcquire(name, result);
        } catch (IllegalArgumentException | IllegalStateException refused) {
            return ToolResult.error(refused.getMessage());
        } catch (IOException busy) {
            return ToolResult.error("Coordinator busy: " + busy.getMessage()
                    + ". Call acquire_lock again; a place already taken in the queue is kept.");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return ToolResult.error("acquire_lock was interrupted; a place already taken in the queue is kept");
        }
    }

    private static ToolResult describeAcquire(String name, CoordinationLockManager.Acquire result) {
        CoordinationLockManager.LockState lock = result.lock();
        CoordinationLockManager.Party holder = lock.getHolder();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("lock", name);
        metadata.put("outcome", result.outcome().name());
        metadata.put("held", result.held());
        metadata.put("position", result.position());
        metadata.put("waiting", lock.getWaiters().size());
        metadata.put("holder", holder.getOwner());
        String waiting = lock.getWaiters().isEmpty() ? ""
                : " " + lock.getWaiters().size() + " session(s) are waiting for it.";
        String output = switch (result.outcome()) {
            case ACQUIRED -> "Lock `" + name + "` acquired. It is yours until release_lock lock_name=" + name
                    + " or the end of this session; release it as soon as the work it guards is finished.";
            case ALREADY_HELD -> "You hold lock `" + name + "` (since " + holder.getSince() + ")." + waiting
                    + " Release it with release_lock lock_name=" + name + " when the work it guards is finished.";
            // Only a process asks this way (lock-hold, lock-run); a session takes the lock itself.
            case COVERED -> "Lock `" + name + "` is held by " + holder.display()
                    + ", which started this work; it runs under that lock.";
            case QUEUED -> "Lock `" + name + "` is held by " + holder.display() + " since " + holder.getSince()
                    + (holder.getPurpose() == null ? "" : " for: " + holder.getPurpose())
                    + ".\nYou are number " + result.position() + " of " + lock.getWaiters().size()
                    + " in the queue. Do not start the work the lock guards."
                    + "\nThe holder has been told you are waiting. When the lock is handed to you this session"
                    + " is woken with a coordinator notice, so you may end the turn. A client that cannot be"
                    + " woken finds the notice with read_messages, or holds a call open with"
                    + " acquire_lock wait_seconds=<n>."
                    + "\nTo give up the place: release_lock lock_name=" + name + ".";
        };
        return ToolResult.success("lock " + result.outcome().name().toLowerCase(Locale.ROOT), output, metadata);
    }

    private ToolResult executeReleaseLock(JsonNode params, ToolContext context) {
        String name = params.path("lock_name").asText("");
        String owner = coordinator.lockOwnerSession();
        boolean force = params.path("force").asBoolean(false);
        try {
            String label = lockOwner(params, context);
            CoordinationLockManager.Release result = force
                    ? coordinator.namedLocks().forceRelease(name,
                            label == null ? owner : label + " (" + owner + ")", params.path("purpose").asText(""))
                    : coordinator.namedLocks().release(name, owner);
            String output = "Lock `" + name + "`: " + result.detail() + ".";
            if (result.changed()) {
                return ToolResult.success("lock released", output, Map.of("lock", name, "released", true));
            }
            return ToolResult.error(output + " Nothing was released. Only its holder releases a lock;"
                    + " force=true with a purpose takes it from another session, and only on the user's instruction.");
        } catch (IllegalArgumentException | IllegalStateException refused) {
            return ToolResult.error(refused.getMessage());
        } catch (IOException busy) {
            return ToolResult.error("Coordinator busy: " + busy.getMessage() + ". Nothing was released; retry.");
        }
    }

    private ToolResult executeQueryLocks() {
        try {
            // Settle first: a script that has exited no longer holds anything.
            coordinator.namedLocks().maintain(coordinator.lockOwnerSession());
            List<CoordinationLockManager.LockState> locks = coordinator.namedLocks().query();
            return ToolResult.success("coordinator locks", CoordinationLockManager.describe(locks),
                    Map.of("count", locks.size()));
        } catch (IOException busy) {
            return ToolResult.error("Coordinator busy: " + busy.getMessage() + "; retry.");
        }
    }

    private ToolResult executeReleaseActivity(JsonNode params) {
        String activityId = params.path("activity_id").asText("");
        if (activityId.isBlank()) {
            return ToolResult.error("activity_id is required for release_activity");
        }
        boolean released;
        try {
            released = coordinator.releaseHighMemoryActivity(activityId);
        } catch (IllegalArgumentException e) {
            return ToolResult.error("Invalid activity_id: " + e.getMessage());
        }
        return released
                ? ToolResult.success("activity released", "Released system activity " + activityId)
                : ToolResult.error("Activity is not owned by this session or no longer exists: " + activityId);
    }

    private ToolResult executePublishProcess(JsonNode params) {
        String processId = params.path("process_id").asText("");
        String command = params.path("command").asText("");
        long pid = params.path("pid").asLong(0);

        if (processId.isEmpty() || command.isEmpty() || pid == 0) {
            return ToolResult.error("process_id, command, and pid are required for publish_process");
        }

        String description = params.path("description").asText(command);
        String state = params.path("state").asText("RUNNING");
        String outputFile = params.path("output_file").asText(null);
        String agentName = params.path("agent_name").asText("unknown");

        coordinator.publishProcess(processId, command, description, pid, state, outputFile, agentName);

        return ToolResult.success("published",
                "Process " + processId + " published to coordination state",
                Map.of("processId", processId));
    }

    private ToolResult executeUnpublishProcess(JsonNode params) {
        String processId = params.path("process_id").asText("");
        if (processId.isEmpty()) {
            return ToolResult.error("process_id is required for unpublish_process");
        }

        boolean removed = coordinator.unpublishProcess(processId);
        if (removed) {
            return ToolResult.success("removed", "Process " + processId + " removed from coordination state");
        } else {
            return ToolResult.success("not_found", "Process " + processId + " not found in coordination state");
        }
    }

    private ToolResult executeAwareness(ToolContext context) {
        List<AgentEntry> agents = coordinator.queryAgents();
        List<EditLockEntry> edits = coordinator.queryEdits();
        List<ProcessCoordEntry> processes = coordinator.queryProcesses();
        List<CoordinationMessage> messages = coordinator.readMessages(mailboxOf(coordinator, context), 100);
        List<CoordinationActivity> activities = coordinator.queryHighMemoryActivities();
        Map<String, Object> capacity;
        try {
            capacity = LocalSubprocessWatchdog.get().sampleCapacityStatus();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            capacity = Map.of("wouldAdmit", false,
                    "reason", "capacity sample interrupted");
        }

        long runningProcesses = processes.stream()
                .filter(p -> "RUNNING".equalsIgnoreCase(p.getState()))
                .count();
        long buildProcesses = processes.stream()
                .filter(ProcessCoordEntry::isRunningState)
                .filter(p -> "high".equals(ResourcePolicy.processClass(coordinator.getProjectRoot(), p)))
                .count();

        StringBuilder sb = new StringBuilder();
        sb.append("Cross-agent awareness snapshot\n");
        sb.append("Time: ").append(Instant.now()).append("\n\n");

        sb.append("Agents active: ").append(agents.size()).append("\n");
        if (agents.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (AgentEntry a : agents) {
                sb.append("  - ").append(a.getAgentName())
                        .append(" [").append(StringUtils.truncate(a.getSessionId(), 18)).append("]")
                        .append(" depth=").append(a.getDepth())
                        .append(" running ").append(formatAge(a.getStartedAt()))
                        .append(" — ").append(StringUtils.truncate(safe(a.getTask()), 90))
                        .append("\n");
            }
        }

        sb.append("\nFiles currently locked: ").append(edits.size()).append("\n");
        if (edits.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (EditLockEntry e : edits) {
                // Full lock id, never truncated: it is the handle release_edit needs and
                // already embeds the owning session (and agent, for agent-scoped locks).
                sb.append("  - ").append(e.getEditType()).append(" ")
                        .append(e.getFilePath())
                        .append(" by ").append(e.getAgentName())
                        .append(" for ").append(formatAge(e.getAcquiredAt()))
                        .append(" lock_id=").append(e.getLockId())
                        .append("\n");
            }
        }

        sb.append("\nProcesses visible across agents: ").append(processes.size())
                .append(" (").append(runningProcesses).append(" running, ")
                .append(buildProcesses).append(" high-resource)\n");
        if (processes.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (ProcessCoordEntry p : processes) {
                sb.append("  - ").append(p.getProcessId())
                        .append(" ").append(p.getState())
                        .append(" resource=").append(ResourcePolicy.processClass(coordinator.getProjectRoot(), p))
                        .append(" pid=").append(p.getPid())
                        .append(" by ").append(p.getAgentName())
                        .append(" [").append(StringUtils.truncate(p.getSessionId(), 18)).append("]")
                        .append(" for ").append(FormatUtils.formatDuration(p.getDuration()))
                        .append(" — ").append(StringUtils.truncate(safe(p.getDescription()), 90))
                        .append("\n");
            }
        }

        sb.append("\nPending coordination messages: ").append(messages.size()).append("\n");
        if (messages.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (CoordinationMessage message : messages.stream().limit(5).toList()) {
                sb.append("  - ").append(message.getMessageId())
                        .append(" from ").append(StringUtils.truncate(message.getSenderSessionId(), 18))
                        .append(" [").append(message.getKind()).append("] — ")
                        .append(StringUtils.truncate(message.getMessage().replace('\n', ' '), 90))
                        .append("\n");
            }
            if (messages.size() > 5) {
                sb.append("  - ... and ").append(messages.size() - 5).append(" more\n");
            }
        }

        sb.append("\nSystem-wide high-memory activities: ").append(activities.size()).append("\n");
        if (activities.isEmpty()) {
            sb.append("  (none)\n");
        } else {
            for (CoordinationActivity activity : activities) {
                sb.append("  - ").append(activity.getKind())
                        .append(" ").append(activity.getActivityId())
                        .append(" by ").append(firstNonBlank(
                                activity.getAgentName(), activity.getSessionId(), "unknown"))
                        .append(" in ").append(activity.getProjectRoot())
                        .append(" — ").append(StringUtils.truncate(
                                safe(activity.getDescription()), 90)).append("\n");
            }
        }

        sb.append("\nHost memory/GPU preflight: ")
                .append(Boolean.TRUE.equals(capacity.get("wouldAdmit")) ? "available" : "constrained")
                .append(" — ").append(capacity.getOrDefault("reason", "current thresholds satisfied"))
                .append("\n");
        Object capacitySnapshot = capacity.get("capacity");
        if (capacitySnapshot != null) {
            sb.append("  ").append(capacitySnapshot).append("\n");
        }

        sb.append("\nCoordination guidance:\n");
        if (!edits.isEmpty()) {
            sb.append("  - Re-read and avoid editing locked files unless you own the listed lock "
                    + "(subagents sharing one session: lock with your own agent_name).\n");
        }
        if (runningProcesses > 0) {
            sb.append("  - Check running process output before launching duplicate builds/tests.\n");
        }
        if (!activities.isEmpty()) {
            sb.append("  - Do not start another high-memory activity until the system lane is released.\n");
        }
        if (agents.size() > 1) {
            sb.append("  - Align with active agents' task scopes before overlapping edits.\n");
        }
        if (!messages.isEmpty()) {
            sb.append("  - Process pending messages, then acknowledge each with ack_message.\n");
        }
        if (edits.isEmpty() && runningProcesses == 0 && activities.isEmpty()
                && agents.size() <= 1 && messages.isEmpty()) {
            sb.append("  - No cross-agent contention detected.\n");
        }

        return ToolResult.success("awareness", sb.toString(),
                Map.of("agents", agents.size(), "edits", edits.size(),
                        "processes", processes.size(), "runningProcesses", runningProcesses,
                        "pendingMessages", messages.size(), "activities", activities.size(),
                        "capacity", capacity));
    }

    private ToolResult executeStatus() {
        String dashboard = coordinator.statusDashboard();
        return ToolResult.success("status", dashboard);
    }

    private static String safe(String text) {
        return text == null ? "" : text;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return null;
    }

    private static String formatAge(Instant since) {
        Duration d = Duration.between(since, Instant.now());
        long totalSeconds = d.getSeconds();
        if (totalSeconds < 60) return totalSeconds + "s";
        long minutes = totalSeconds / 60;
        long seconds = totalSeconds % 60;
        if (minutes < 60) return minutes + "m" + seconds + "s";
        long hours = minutes / 60;
        minutes = minutes % 60;
        return hours + "h" + minutes + "m";
    }

}
