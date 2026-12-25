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

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.SubagentTelemetry;
import ai.kompile.cli.main.chat.config.IdleTimeoutInputStream;
import ai.kompile.cli.main.chat.config.ProviderConnectivityPolicy;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.utils.StringUtils;
import ai.kompile.cli.main.chat.enforcer.CoordinationMessageMandate;
import ai.kompile.cli.main.chat.enforcer.EnforcerToolCallDecision;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.EditCoordinatorTool;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.ProgressTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.workflow.WorkflowController;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamEnforcement;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs subagents by sending tasks to the kompile-app server's agent streaming
 * endpoint, with local tool execution and proper terminal rendering.
 *
 * Renders subagent activity with box-drawing characters and tool call
 * status indicators, comparable to OpenCode's SubtaskPart rendering.
 */
public class ServerSubagentRunner implements SubagentRunner {

    private final String baseUrl;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final PermissionService permissionService;
    private final TerminalRenderer renderer;
    private final ProviderConnectivityPolicy connectivityPolicy =
            ProviderConnectivityPolicy.forProvider("kompile");
    private volatile LifecycleListener lifecycleListener;
    private volatile ReminderManager reminderManager;
    private final Map<String, ServerSession> sessions = new ConcurrentHashMap<>();

    private static final class ServerSession {
        private final String id;
        private final ToolContext parentContext;
        /** The workflow participant this child runs as; {@code null} outside a workflow team. */
        private final WorkflowTeamEnforcement workflow;
        /** How rows name this child (see {@link DirectSubagentRunner#displayName}). */
        private final String label;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean terminalClaimed = new AtomicBoolean(false);
        private final AtomicReference<java.io.InputStream> responseBody = new AtomicReference<>();
        private final SubagentTelemetry telemetry =
                new SubagentTelemetry();
        private final ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker failedEditTracker =
                new ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Tracker();
        private volatile String remoteProcessId;
        private volatile Thread ownerThread;
        private volatile ReportWatch reportWatch;

        private ServerSession(String id, ToolContext parentContext, WorkflowTeamEnforcement workflow,
                              String label) {
            this.id = id;
            this.parentContext = parentContext;
            this.workflow = workflow;
            this.label = label;
        }
    }

    public ServerSubagentRunner(String baseUrl, ToolRegistry toolRegistry,
                                 PermissionService permissionService, ObjectMapper objectMapper,
                                 TerminalRenderer renderer) {
        this.baseUrl = baseUrl;
        this.httpClient = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(
                connectivityPolicy.connectTimeout());
        this.objectMapper = objectMapper;
        this.toolRegistry = toolRegistry;
        this.permissionService = permissionService;
        this.renderer = renderer;
    }

    @Override
    public void setLifecycleListener(LifecycleListener listener) {
        this.lifecycleListener = listener;
    }

    @Override
    public void setReminderManager(ReminderManager reminderManager) {
        this.reminderManager = reminderManager;
    }

    /** Exit gate state shared by a run and its report follow-ups: one run id, one verdict. */
    private static final class ReportWatch {
        private final AtomicBoolean posted = new AtomicBoolean();
        private volatile String runId;
        /** Token/runtime/session limits shared by the run and its report follow-ups (#3). */
        private volatile SubagentBudget budget;
        /** Set once a limit stopped the main run: report follow-ups are the wind-down. */
        private volatile boolean windingDown;
        /** The run's project token journal (dashboards), shared with its follow-ups. */
        private volatile SubagentUsageJournal usageJournal;

        boolean hardStopped() {
            SubagentBudget b = budget;
            return b != null && b.state() == SubagentBudget.State.HARD_STOP;
        }
    }

    @Override
    public String runSubagent(AgentConfig agent, String prompt, ToolContext parentContext) throws Exception {
        // The server owns model selection and does not expose a verifiable model id here.
        try (SubagentAdmission.Lease admission = SubagentAdmission.acquire("kompile", null,
                parentContext == null ? null : parentContext.getSessionId())) {
            ReportWatch watch = new ReportWatch();
            watch.budget = SubagentBudget.of(agent.getTokenBudget(), agent.getContextCeilingTok(),
                    agent.getBudgetComponents(), agent.getCostBudgetUsd()).withSessionTally(admission.sessionTally());
            String result = runAdmittedSubagent(agent, prompt, parentContext, watch);
            // Exit gate: server runs keep no context between requests, so the follow-up
            // carries the answer it should report. After a limit stop the follow-up is the
            // wind-down (write the report); it runs until the hard margin, never past it.
            if (offersReportTool(agent)) {
                for (int reminder = 0; reminder < SubagentReportGate.MAX_REMINDERS && !watch.posted.get()
                        && !parentContext.isAborted() && !watch.hardStopped()
                        && (result == null || !result.endsWith("[Subagent aborted]")); reminder++) {
                    runAdmittedSubagent(agent, SubagentReportGate.reminder(result), parentContext, watch);
                }
            }
            return result;
        }
    }

    private boolean offersReportTool(AgentConfig agent) {
        return toolRegistry.getToolsForAgent(agent).stream().anyMatch(tool -> "progress".equals(tool.id()));
    }

    /**
     * Charge one settled request's usage from a server {@code stats} event, never the same
     * tokens twice. Lanes that relay per-request usage reports send them as
     * {@code {isError, tokenMetrics}} (harness client) or as a zero-duration, zero-cost stats
     * (session worker), and then repeat the same counts in a turn summary; lanes without usage
     * reports (API and subprocess executors) send only the summary. So a usage report always
     * counts, and a summary counts only while the run has produced no usage report.
     *
     * @return whether this run has now produced a usage report (pass it to the next call)
     */
    boolean recordStatsUsage(SubagentBudget budget, String data, boolean usageReportsSeen) {
        return recordStatsUsage(budget, null, null, data, usageReportsSeen);
    }

    /** As above, also journaling each counted request for the token dashboards. */
    boolean recordStatsUsage(SubagentBudget budget, SubagentUsageJournal journal, String data,
                             boolean usageReportsSeen) {
        return recordStatsUsage(budget, journal, null, data, usageReportsSeen);
    }

    /** As above, also feeding the child's live telemetry (activity rows, process panel, web). */
    boolean recordStatsUsage(SubagentBudget budget, SubagentUsageJournal journal,
                             SubagentTelemetry telemetry, String data,
                             boolean usageReportsSeen) {
        try {
            JsonNode stats = objectMapper.readTree(data);
            if (stats == null || !stats.isObject()) return usageReportsSeen;
            JsonNode tokens = stats.path("tokenMetrics");
            if (!tokens.isObject()) return usageReportsSeen;
            boolean usageReport = (stats.size() == 2 && stats.has("isError"))
                    || (stats.has("durationMs") && stats.path("durationMs").asLong(-1) == 0
                        && stats.path("costUsd").asDouble(-1) == 0
                        && tokens.path("totalGenerationMs").asLong(-1) == 0);
            if (!usageReport && usageReportsSeen) return true; // a summary repeating counted reports
            long input = tokens.path("inputTokens").asLong(0);
            long output = tokens.path("outputTokens").asLong(0);
            long read = tokens.path("cacheReadTokens").asLong(0);
            long creation = tokens.path("cacheCreationTokens").asLong(0);
            budget.recordUsage(input, output, read, creation);
            if (journal != null) {
                journal.route(null, tokens.path("model").asText(null));
                journal.record(input, output, read, creation);
            }
            if (telemetry != null) {
                telemetry.usage(input, output, read, creation);
                if (budget.hasLimits()) telemetry.put("budget_pct", Integer.toString(budget.budgetPercent()));
                if (budget.activeMillis() > 0) telemetry.put("active_ms", Long.toString(budget.activeMillis()));
            }
            long context = tokens.has("contextInputTokens")
                    ? tokens.path("contextInputTokens").asLong(0) : input + read + creation;
            if (context > 0) budget.recordContext(context);
            return usageReportsSeen || usageReport;
        } catch (Exception malformed) {
            // A malformed stats line carries no usage; accounting continues with the next one.
            return usageReportsSeen;
        }
    }

    /**
     * Turn-boundary limit decision for the server lane: the first time a limit is reached the
     * remote run is cancelled server-side (walking away would leave it billing) and the report
     * follow-up becomes the wind-down; during the wind-down only the hard margin stops it.
     * Returns the termination marker, or {@code null} to continue.
     */
    private String limitStop(ReportWatch watch, String subagentId, String label, ToolContext parentContext) {
        SubagentBudget budget = watch.budget;
        if (budget == null || !budget.hasLimits()) return null;
        SubagentBudget.State state = budget.enforce(watch.posted.get());
        boolean stop = state == SubagentBudget.State.HARD_STOP
                || (state == SubagentBudget.State.CHECKPOINT && !watch.windingDown);
        if (!stop) return null;
        watch.windingDown = true;
        cancel(subagentId);
        emitActivity(subagentId, "limit reached",
                renderer.renderSubagentStatus(label, "limit reached; stopping at the end of the model turn"),
                parentContext);
        notifyStatus(subagentId, "stopped at its limit");
        return budget.resultMarker(watch.posted.get());
    }

    private String runAdmittedSubagent(AgentConfig agent, String prompt, ToolContext parentContext,
                                       ReportWatch watch) throws Exception {
        if ((agent.getModelOverride() != null && !agent.getModelOverride().isBlank())
                || (agent.getThinkingOverride() != null && !agent.getThinkingOverride().isBlank())
                || (agent.getProviderOverride() != null && !agent.getProviderOverride().isBlank())
                || (agent.getAuthenticationMethodOverride() != null && !agent.getAuthenticationMethodOverride().isBlank())) {
            throw new IllegalArgumentException("Server-backed chat task does not support model/thinking overrides or provider/authentication_method selection. "
                    + "Use direct-model chat or the MCP task tool; no agent was launched.");
        }
        WorkflowTeamEnforcement workflow =
                WorkflowSessionContext.participantEnforcement(agent.getWorkflowParticipant(), parentContext);
        // No model in the label: a participant bound to one was refused above.
        String label = DirectSubagentRunner.displayName(agent,
                workflow == null ? null : workflow.callerParticipant(), null);
        long startTime = System.currentTimeMillis();
        String subagentId = agent.getName() + "-"
                + UUID.randomUUID().toString().substring(0, 8);
        ServerSession session = new ServerSession(subagentId, parentContext, workflow, label);
        session.ownerThread = Thread.currentThread();
        session.reportWatch = watch;
        if (watch.runId == null) watch.runId = subagentId;
        if (watch.usageJournal == null) {
            // One journal per logical run: report follow-ups add to the first run's entries.
            watch.usageJournal = SubagentUsageJournal.open(watch.runId,
                    parentContext == null ? null : parentContext.getSessionId(),
                    parentContext == null ? null : parentContext.getWorkingDirectory(),
                    agent.getName(), "kompile", null, () -> {
                        SubagentBudget b = watch.budget;
                        return b == null ? 0 : b.activeMillis();
                    }, 0);
        }
        sessions.put(subagentId, session);
        // On the bus under its own id, so mail addressed to it reaches a mailbox it drains.
        CoordinationStateManager coordinator = EditCoordinatorTool.coordinatorOf(toolRegistry);
        if (coordinator != null) {
            coordinator.registerHostedAgent(subagentId, StringUtils.truncate(prompt, 200), agent.getName(), 1);
        }
        if (lifecycleListener != null) {
            lifecycleListener.onSubagentStart(subagentId, label, StringUtils.truncate(prompt, 60));
            session.telemetry.put("source", "kompile server");
            lifecycleListener.onSubagentMetadata(subagentId, session.telemetry.snapshot());
        }
        emitActivity(subagentId, "connecting",
                renderer.renderSubagentStart(label, StringUtils.truncate(prompt, 80)),
                parentContext);
        String reminderContent = ReminderManager.reminderBlockContent(prompt);
        if (reminderContent != null) {
            emitActivity(subagentId, "connecting",
                    renderer.renderReminderSection(reminderContent), parentContext);
        }

        notifyStatus(subagentId, "connecting");
        int reconnectAttempts = 0;
        // A tool_call was executed locally during ANY attempt: reconnecting would
        // duplicate those side effects (and the run must fail so its locks release),
        // so this gates both the reconnect and the fail-fast paths.
        boolean sawToolSideEffects = false;
        // Set while a reconnect iteration is starting so the iteration finally skips
        // the terminal teardown (locks, session registration, end notification).
        boolean reconnecting = false;
        while (true) try {
        // Build the system prompt with available tools and the parent's project context.
        String agentPrompt = agent.getSystemPrompt() == null ? "" : agent.getSystemPrompt();
        String systemPrompt = agentPrompt + "\n\n" +
                toolRegistry.buildToolDescriptionsText(agent);
        String projectPrompt = ProjectChatContext.load(parentContext.getWorkingDirectory())
                .renderSystemPrompt();
        if (!projectPrompt.isBlank()) {
            systemPrompt += "\n\n" + projectPrompt;
        }
        String memoryBrief = MemoryTool.subagentMemoryBrief(parentContext.getWorkingDirectory());
        if (!memoryBrief.isBlank()) {
            systemPrompt += "\n\n" + memoryBrief;
        }
        DirectSubagentSupervision.Contract contract = parentContext.getSubagentSupervision();
        String required = contract == null ? WorkflowController.requiredMemoryContext(parentContext.getWorkingDirectory())
                : contract.workflow().memoryContext();
        if (!required.isBlank()) systemPrompt += "\n\n" + WorkflowController.requiredMemorySection(required);
        if (workflow != null) {
            systemPrompt += "\n\n" + workflow.participantBrief();
        }
        if (offersReportTool(agent)) {
            systemPrompt += "\n\n" + SubagentReportGate.GUIDANCE;
        }

        // Send to server agent endpoint
        ObjectNode request = objectMapper.createObjectNode();
        String taskPrompt = MemoryTool.withTaskMemory(parentContext.getWorkingDirectory(), prompt);
        request.put("message", reminderManager == null ? taskPrompt : reminderManager.prependTo(taskPrompt));
        request.put("agentName", "claude");
        request.put("enableRag", false);
        request.put("workingDirectory", parentContext.getWorkingDirectory().toAbsolutePath().toString());
        request.put("skipPermissions", true);
        request.put("timeoutSeconds", 120);
        request.put("systemPromptOverride", systemPrompt);

        String body = objectMapper.writeValueAsString(request);

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/agents/chat/stream"))
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .timeout(connectivityPolicy.requestTimeout())
                .build();

        HttpResponse<java.io.InputStream> response = null;
        for (int attempt = 1; attempt <= connectivityPolicy.maxAttempts(); attempt++) {
            try {
                response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
                if (connectivityPolicy.isRetryableStatus(response.statusCode())
                        && attempt < connectivityPolicy.maxAttempts()) {
                    response.body().close();
                    waitForRetry(subagentId, attempt,
                            "HTTP " + response.statusCode(), parentContext);
                    continue;
                }
                break;
            } catch (Exception failure) {
                if (!connectivityPolicy.isRetryableFailure(failure)
                        || attempt == connectivityPolicy.maxAttempts()) {
                    throw failure;
                }
                waitForRetry(subagentId, attempt,
                        failure.getMessage() == null
                                ? failure.getClass().getSimpleName() : failure.getMessage(),
                        parentContext);
            }
        }
        if (response == null) throw new IOException("Subagent could not connect to Kompile");

        if (response.statusCode() != 200) {
            response.body().close();
            emitActivity(subagentId, "failed · HTTP " + response.statusCode(),
                    renderer.renderSubagentError(label,
                            "HTTP " + response.statusCode()), parentContext);
            throw new Exception("Subagent HTTP " + response.statusCode());
        }
        notifyStatus(subagentId, "thinking");

        // Active-runtime clock: the gap between stream events counts as model time, except
        // while a requested tool executes locally (the clock restarts after each tool).
        long activeClock = System.nanoTime();
        // Whether this stream relayed per-request usage reports (its summaries then repeat them).
        boolean usageReportsSeen = false;

        // Parse SSE stream and collect response
        StringBuilder fullResponse = new StringBuilder();
        java.io.InputStream guardedBody = new IdleTimeoutInputStream(
                response.body(), connectivityPolicy.streamIdleTimeout());
        session.responseBody.set(guardedBody);

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(guardedBody))) {
            String eventType = null;
            StringBuilder dataBuffer = new StringBuilder();
            boolean terminalEvent = false;
            String line;

            while ((line = reader.readLine()) != null) {
                if (session.cancelled.get() || parentContext.isAborted()) {
                    emitActivity(subagentId, "aborted",
                            renderer.renderSubagentError(label, "Aborted"), parentContext);
                    notifyStatus(subagentId, "aborted");
                    return fullResponse + "\n[Subagent aborted]";
                }

                if (line.startsWith("event:")) {
                    eventType = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    dataBuffer.append(line.substring(5).trim());
                } else if (line.isEmpty() && eventType != null) {
                    String data = dataBuffer.toString();
                    terminalEvent = terminalEvent || "complete".equals(eventType)
                            || "cancelled".equals(eventType) || "error".equals(eventType);
                    long eventNanos = System.nanoTime();
                    SubagentBudget budget = watch.budget;
                    if (budget != null) budget.recordActiveTime((eventNanos - activeClock) / 1_000_000L);
                    activeClock = eventNanos;
                    switch (eventType) {
                        case "stats": {
                            // A settled model request: charge its usage, then this is a turn
                            // boundary where a reached limit stops the run.
                            if (budget != null) {
                                usageReportsSeen = recordStatsUsage(budget, watch.usageJournal, session.telemetry,
                                        data, usageReportsSeen);
                                if (lifecycleListener != null) {
                                    lifecycleListener.onSubagentMetadata(subagentId, session.telemetry.snapshot());
                                }
                            }
                            String stop = limitStop(watch, subagentId, label, parentContext);
                            if (stop != null) return fullResponse + "\n\n" + stop;
                            break;
                        }
                        case "start":
                            try {
                                JsonNode start = objectMapper.readTree(data);
                                session.remoteProcessId = start.path("processId").asText(null);
                                if (session.remoteProcessId == null
                                        || session.remoteProcessId.isBlank()) {
                                    session.remoteProcessId = start.path("process_id").asText(null);
                                }
                            } catch (Exception ignored) {
                            }
                            break;
                        case "chunk":
                            notifyStatus(subagentId, "responding");
                            String chunk = data;
                            if (chunk.startsWith("\"") && chunk.endsWith("\"")) {
                                try { chunk = objectMapper.readValue(chunk, String.class); }
                                catch (Exception ignored) {}
                            }
                            fullResponse.append(chunk);
                            session.telemetry.stream(chunk);
                            if (lifecycleListener != null) lifecycleListener.onSubagentMetadata(
                                    subagentId, session.telemetry.snapshot());
                            emitOutput(subagentId, chunk);
                            break;

                        case "tool_call": {
                            // The model finished its response and asks for a tool: stop here,
                            // before the tool runs, when a limit was reached during it.
                            String stop = limitStop(watch, subagentId, label, parentContext);
                            if (stop != null) return fullResponse + "\n\n" + stop;
                            String toolResult = handleToolCall(
                                    data, subagentId, agent, parentContext, session);
                            sawToolSideEffects = true;
                            activeClock = System.nanoTime(); // tool execution is not model time
                            break;
                        }

                        case "error":
                            try {
                                JsonNode error = objectMapper.readTree(data);
                                String errMsg = error.path("message").asText(data);
                                fullResponse.append("\n[Error: ").append(errMsg).append("]");
                                emitActivity(subagentId, "failed · "
                                                + TerminalRenderer.truncatePreview(errMsg, 72),
                                        renderer.renderSubagentError(label, errMsg), parentContext);
                                notifyStatus(subagentId, "failed · " + errMsg);
                            } catch (Exception e) {
                                fullResponse.append("\n[Error: ").append(data).append("]");
                                notifyStatus(subagentId, "failed");
                            }
                            break;
                        case "complete":
                        case "cancelled":
                            break;
                    }
                    eventType = null;
                    dataBuffer.setLength(0);
                }
            }
            if (!session.cancelled.get() && !parentContext.isAborted() && !terminalEvent) {
                if (sawToolSideEffects) {
                    // Tools already ran: replaying would duplicate them and a swallowed
                    // failure would leak the locks they registered, so fail the run.
                    throw new IOException("Subagent connection closed before a terminal event");
                }
                if (fullResponse.length() > 0) {
                    // Text already streamed to the live view: keep it rather than resending.
                    fullResponse.append("\n[Subagent connection closed before it finished; "
                            + "kept the partial response]");
                }
                // Otherwise nothing happened: the catch below reconnects.
            }
        }

        long durationMs = System.currentTimeMillis() - startTime;
        String result = fullResponse.toString().trim();

        if (!session.terminalClaimed.compareAndSet(false, true)) {
            notifyStatus(subagentId, "aborted");
            return result + "\n[Subagent aborted]";
        }

        if (!result.isBlank()) emitActivity(subagentId, "responded", "", parentContext);
        notifyStatus(subagentId, "completed");
        emitActivity(subagentId, "completed",
                renderer.renderSubagentComplete(label, durationMs), parentContext);

        return result.isEmpty() ? "(subagent returned empty response)" : result;
        } catch (Exception e) {
            if (session.cancelled.get() || parentContext.isAborted()
                    || e instanceof InterruptedException) {
                notifyStatus(subagentId, "aborted");
                emitActivity(subagentId, "aborted",
                        renderer.renderSubagentError(label, "Aborted"), parentContext);
                return "[Subagent aborted]";
            }
            // Nothing streamed and no tool ran: reconnect with the remaining bounded
            // budget before giving up. Any prior side effect forces the failure through.
            if (connectivityPolicy.isRetryableFailure(e)
                    && !sawToolSideEffects
                    && reconnectAttempts < connectivityPolicy.maxAttempts() - 1) {
                reconnectAttempts++;
                reconnecting = true;
                notifyStatus(subagentId, "reconnecting " + (reconnectAttempts + 1) + "/"
                        + connectivityPolicy.maxAttempts());
                try {
                    waitForRetry(subagentId, reconnectAttempts,
                            e.getMessage() == null
                                    ? e.getClass().getSimpleName() : e.getMessage(),
                            parentContext);
                } catch (InterruptedException interrupted) {
                    notifyStatus(subagentId, "aborted");
                    return "[Subagent aborted]";
                }
            }
            notifyStatus(subagentId, "failed · " + e.getClass().getSimpleName());
            emitActivity(subagentId, "failed · " + e.getClass().getSimpleName(),
                    renderer.renderSubagentError(label, e.getMessage()), parentContext);
            throw e;
        } finally {
            if (reconnecting) {
                // A reconnect attempt follows: keep the session, locks and registration
                // and let the while(true) loop iterate.
                reconnecting = false;
            } else {
                java.io.InputStream bodyStream = session.responseBody.getAndSet(null);
                if (bodyStream != null) {
                    try { bodyStream.close(); } catch (Exception ignored) { }
                }
                session.ownerThread = null;
                if (session.cancelled.get()) Thread.interrupted();
                // The run is over (completed, failed or cancelled): free every edit lock it took
                // under its coordination identity now, before anyone is told it ended.
                EditCoordinatorTool.releaseAgentLocks(toolRegistry, subagentId);
                if (coordinator != null) coordinator.deregisterHostedAgent(subagentId);
                sessions.remove(subagentId, session);
                if (lifecycleListener != null) {
                    lifecycleListener.onSubagentEnd(subagentId);
                }
            }
        }
    }

    private void waitForRetry(String subagentId, int failedAttempt, String reason,
                              ToolContext parentContext) throws InterruptedException {
        Duration delay = connectivityPolicy.retryDelay(failedAttempt, null);
        String status = "reconnecting " + (failedAttempt + 1) + "/"
                + connectivityPolicy.maxAttempts() + " in " + delay.toMillis()
                + " ms (" + reason + ")";
        // The live subagent status is replaced on recovery/completion. Do not
        // also append a stale connection-loss notification to its output.
        notifyStatus(subagentId, status);
        long deadline = System.nanoTime() + delay.toNanos();
        while (System.nanoTime() < deadline) {
            if (parentContext.isAborted()) throw new InterruptedException("Subagent aborted");
            long remaining = deadline - System.nanoTime();
            TimeUnit.NANOSECONDS.sleep(Math.min(
                    remaining, TimeUnit.MILLISECONDS.toNanos(100)));
        }
    }

    @Override
    public boolean canCancel(String subagentId) {
        ServerSession session = sessions.get(subagentId);
        return session != null && !session.terminalClaimed.get() && !session.cancelled.get();
    }

    @Override
    public boolean cancel(String subagentId) {
        ServerSession session = sessions.get(subagentId);
        if (session == null || !session.terminalClaimed.compareAndSet(false, true)) return false;
        session.cancelled.set(true);
        notifyStatus(subagentId, "cancelling");
        java.io.InputStream bodyStream = session.responseBody.getAndSet(null);
        if (bodyStream != null) {
            try { bodyStream.close(); } catch (Exception ignored) { }
        }
        if (session.remoteProcessId != null && !session.remoteProcessId.isBlank()) {
            try {
                httpClient.sendAsync(HttpRequest.newBuilder(
                                URI.create(baseUrl + "/api/agents/chat/cancel/"
                                        + session.remoteProcessId))
                        .timeout(Duration.ofSeconds(5))
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(), HttpResponse.BodyHandlers.discarding());
            } catch (RuntimeException ignored) {
            }
        }
        Thread owner = session.ownerThread;
        if (owner != null && owner != Thread.currentThread()) owner.interrupt();
        return true;
    }

    private void notifyStatus(String subagentId, String status) {
        if (lifecycleListener != null) {
            lifecycleListener.onSubagentStatus(subagentId, status);
        }
    }

    private String handleToolCall(String data, String subagentId,
                                  AgentConfig agent, ToolContext parentContext,
                                  ServerSession session) {
        try {
            JsonNode toolCall = objectMapper.readTree(data);
            String toolName = toolCall.path("name").asText("");
            JsonNode arguments = toolCall.path("arguments");
            String rawInput = arguments == null ? "" : arguments.toString();
            session.telemetry.tool();
            if (lifecycleListener != null) lifecycleListener.onSubagentMetadata(subagentId, session.telemetry.snapshot());
            String callSummary = TerminalRenderer.summarizeToolCall(toolName, rawInput, 88);
            emitActivity(subagentId, callSummary + " …",
                    renderer.renderToolCallStart(toolName, rawInput), parentContext);

            CliTool tool = toolRegistry.get(toolName);
            if (tool == null) {
                ToolResult failed = ToolResult.error("Tool not found: " + toolName);
                emitActivity(subagentId, callSummary + " ✗ unknown tool",
                        renderer.renderSubagentToolCall(toolName, rawInput, failed), parentContext);
                return "Tool not found: " + toolName;
            }

            List<CliTool> allowed = toolRegistry.getToolsForAgent(agent);
            boolean hasAccess = allowed.stream().anyMatch(t -> t.id().equals(toolName));
            if (!hasAccess) {
                ToolResult failed = ToolResult.error("Tool not available to subagent: " + toolName);
                emitActivity(subagentId, callSummary + " ✗ unavailable",
                        renderer.renderSubagentToolCall(toolName, rawInput, failed), parentContext);
                return "Tool not available to subagent: " + toolName;
            }

            // The subagent's own mailbox gates its calls, never its parent's.
            EnforcerToolCallDecision mailMandate = CoordinationMessageMandate.evaluate(
                    toolName, rawInput, EditCoordinatorTool.coordinatorOf(toolRegistry), subagentId);
            if (mailMandate != null) {
                String refused = "Not executed: " + mailMandate.blockMessage()
                        + "\n" + mailMandate.getCorrectionPrompt();
                emitActivity(subagentId, callSummary + " ✗ mailbox has pending messages",
                        renderer.renderSubagentToolCall(toolName, rawInput, ToolResult.error(refused)),
                        parentContext);
                return refused;
            }

            EnforcerToolCallDecision failedEditMandate = session.failedEditTracker.evaluate(
                    toolName, rawInput, parentContext.getWorkingDirectory());
            if (failedEditMandate != null) {
                String refused = "Not executed: " + failedEditMandate.blockMessage()
                        + "\n" + failedEditMandate.getCorrectionPrompt();
                emitActivity(subagentId, callSummary + " ✗ pending failed edit must be applied first",
                        renderer.renderSubagentToolCall(toolName, rawInput, ToolResult.error(refused)),
                        parentContext);
                return refused;
            }

            ToolContext subContext = new ToolContext(
                    parentContext.getSessionId() + "-sub",
                    agent,
                    permissionService,
                    parentContext.getWorkingDirectory(),
                    toolRegistry
            );
            subContext.markSupervisedChild();
            subContext.bindWorkflow(session.workflow);
            // Sibling subagents share the parent's coordination session; their own id
            // scopes edit-lock ownership so they arbitrate against each other.
            subContext.setCoordinationAgent(subagentId);
            subContext.bindCoordinator(parentContext.getCoordinator());
            ReportWatch watch = session.reportWatch;
            subContext.bindProgressReport(ProgressTool.reportSessionFor(parentContext),
                    watch == null || watch.runId == null ? subagentId : watch.runId);
            subContext.linkAbortCheck(
                    () -> session.cancelled.get() || parentContext.isAborted());
            subContext.setOutputConsumer(parentContext.getOutputConsumer());

            ToolResult result = tool.execute(arguments, subContext);
            session.failedEditTracker.observeToolResult(toolName, arguments, result,
                    parentContext.getWorkingDirectory());
            if (watch != null && !result.isError() && SubagentReportGate.isReportPost(toolName, arguments)) {
                watch.posted.set(true);
            }
            String outcome = TerminalRenderer.summarizeToolResult(result, 72);
            emitActivity(subagentId,
                    callSummary + (result.isError() ? " ✗ " : " ✓ ") + outcome,
                    renderer.renderSubagentToolCall(toolName, rawInput, result), parentContext);
            return result.getOutput();

        } catch (ToolExecutionException e) {
            emitActivity(subagentId, "tool failed · "
                            + TerminalRenderer.truncatePreview(e.getMessage(), 72),
                    renderer.renderSubagentError(session.label, e.getMessage()), parentContext);
            return "Tool execution failed: " + e.getMessage();
        } catch (Exception e) {
            emitActivity(subagentId, "tool event malformed",
                    renderer.renderSubagentError(session.label, e.getMessage()), parentContext);
            return "Error parsing tool call: " + e.getMessage();
        }
    }

    private void emitActivity(String subagentId, String summary, String detail,
                              ToolContext parentContext) {
        if (lifecycleListener != null) {
            lifecycleListener.onSubagentActivity(subagentId, summary, detail);
        } else {
            parentContext.emitOutput(detail);
        }
    }

    private void emitOutput(String subagentId, String chunk) {
        LifecycleListener listener = lifecycleListener;
        if (listener != null) listener.onSubagentOutput(subagentId, chunk);
    }

}
