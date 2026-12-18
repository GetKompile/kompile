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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.mcp.McpSseClient;
import ai.kompile.cli.main.auth.AuthCommand;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.OAuthClientSettings;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.source.erp.ErpSourceConfiguration;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRunController;
import ai.kompile.cli.main.chat.crawl.CrawlRunStore;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.AgenticChatLoop;
import ai.kompile.cli.main.chat.agent.HarnessInstaller;
import ai.kompile.cli.main.chat.agent.SubagentBreakdown;
import ai.kompile.cli.main.extensions.OptionalToolAvailability;
import ai.kompile.cli.main.chat.config.AutoCompactSettings;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ClaudeMcpServer;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.acp.AcpSlashCommand;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelCatalogSelection;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.SetupWizard;
import ai.kompile.cli.main.config.ToolGatewayWizard;
import ai.kompile.cli.main.sources.HarnessSourceRegistry;
import ai.kompile.cli.main.sync.PeerConnectivityInspector;
import ai.kompile.cli.main.chat.enforcer.DirectionJudge;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.enforcer.EnforcerMenuWizard;
import ai.kompile.cli.main.chat.enforcer.EnforcerSetupWizard;
import ai.kompile.cli.main.chat.enforcer.JudgeControl;
import ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate;
import ai.kompile.cli.main.chat.exec.ChatAttachmentLoader;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.CompactionProgressIndicator;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.onboarding.ExplainCommand;
import ai.kompile.cli.main.onboarding.OnboardCommand;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.roles.RoleWizard;
import ai.kompile.cli.main.chat.skill.SkillConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import org.jline.reader.LineReader;
import ai.kompile.cli.main.chat.tools.*;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.workflow.WorkflowController;
import ai.kompile.cli.main.usage.QuotaSampler;
import ai.kompile.cli.main.usage.UsageAlarmsCommand;
import ai.kompile.cli.main.usage.UsageCostCommand;
import ai.kompile.cli.main.chat.workflow.WorkflowPolicy;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamCommand;
import ai.kompile.cli.main.chat.workflow.WorkflowWizard;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Routes slash commands entered in the chat REPL to their corresponding handler methods.
 * Extracts all /command handling logic from ChatRepl to keep it focused.
 */
public class ChatCommandRouter {

    private static final Set<String> JUDGE_CONTROL_COMMANDS = Set.of(
            "status", "show", "on", "enable", "resume", "off", "disable", "pause",
            "global", "workflow", "direction", "memory", "failed-edit", "failed_edit", "policy", "init", "setup", "config",
            "rules", "reload", "delete", "remove", "run", "start", "launch", "chat",
            "talk", "ask", "feedback", "guidance", "override", "bypass", "allow-next",
            "approve", "judgements", "history", "cost", "restart", "agent", "help", "usage");

    static JudgeCommand parseJudgeCommand(String args) {
        String normalized = args == null ? "" : args.trim();
        if (normalized.isBlank()) return new JudgeCommand("status", "");
        String[] command = normalized.split("\\s+", 2);
        String subcommand = command[0].toLowerCase(Locale.ROOT);
        String remainder = command.length > 1 ? command[1].trim() : "";
        if (!JUDGE_CONTROL_COMMANDS.contains(subcommand)) {
            return new JudgeCommand("chat", normalized);
        }
        if ("ask".equals(subcommand)) subcommand = "chat";
        return new JudgeCommand(subcommand, remainder);
    }

    record JudgeCommand(String subcommand, String arguments) { }

    // References to shared REPL state
    private final ChatRepl repl;
    private final ChatMessageHandler messageHandler;
    private final MessageQueueManager queueManager;
    private final SessionLifecycleManager lifecycleManager;

    // Direct references to frequently-used REPL state
    private final McpSseClient mcpClient;
    private final ObjectMapper objectMapper;
    private final String sessionId;
    private final boolean localMode;
    private final ChatHistory chatHistory;
    private final ChatSessionMetrics sessionMetrics;
    private final TerminalRenderer renderer;
    private final AsciiRenderer ascii;
    private final AgentRegistry agentRegistry;
    private final SkillRegistry skillRegistry;
    private final RoleManager roleManager;
    private final ToolRegistry toolRegistry;
    private final PermissionService permissionService;
    private final AgenticChatLoop agenticLoop;
    private final BackgroundTaskManager backgroundTaskManager;
    private final BackgroundProcessManager processManager;
    private final ai.kompile.cli.main.chat.tui.StatusBar statusBar;
    private final List<ChatRepl.PendingAttachment> pendingAttachments;
    private final ReminderManager reminderManager;
    private String serverCustomSystemPrompt;
    private ResourceMonitorCommands resourceMonitor;

    // Mutable state that the router can modify via ChatRepl accessors
    // (these are updated by individual handlers and ChatRepl reads them back)

    public ChatCommandRouter(
            ChatRepl repl,
            ChatMessageHandler messageHandler,
            MessageQueueManager queueManager,
            SessionLifecycleManager lifecycleManager,
            McpSseClient mcpClient,
            ObjectMapper objectMapper,
            String sessionId,
            boolean localMode,
            ChatHistory chatHistory,
            ChatSessionMetrics sessionMetrics,
            TerminalRenderer renderer,
            AsciiRenderer ascii,
            AgentRegistry agentRegistry,
            SkillRegistry skillRegistry,
            RoleManager roleManager,
            ToolRegistry toolRegistry,
            PermissionService permissionService,
            AgenticChatLoop agenticLoop,
            BackgroundTaskManager backgroundTaskManager,
            BackgroundProcessManager processManager,
            ai.kompile.cli.main.chat.tui.StatusBar statusBar,
            List<ChatRepl.PendingAttachment> pendingAttachments,
            ReminderManager reminderManager) {
        this.repl = repl;
        this.messageHandler = messageHandler;
        this.queueManager = queueManager;
        this.lifecycleManager = lifecycleManager;
        this.mcpClient = mcpClient;
        this.objectMapper = objectMapper;
        this.sessionId = sessionId;
        this.localMode = localMode;
        this.chatHistory = chatHistory;
        this.sessionMetrics = sessionMetrics;
        this.renderer = renderer;
        this.ascii = ascii;
        this.agentRegistry = agentRegistry;
        this.skillRegistry = skillRegistry;
        this.roleManager = roleManager;
        this.toolRegistry = toolRegistry;
        this.permissionService = permissionService;
        this.agenticLoop = agenticLoop;
        this.backgroundTaskManager = backgroundTaskManager;
        this.processManager = processManager;
        this.statusBar = statusBar;
        this.pendingAttachments = pendingAttachments;
        this.reminderManager = reminderManager;

        // The chat's own role_manager tool (assign_role with no explicit agent) must
        // switch this chat's running agent exactly like /role does, instead of only
        // updating RoleManager bookkeeping while claiming the agent changed. Other
        // RoleManagerTool instances (MCP server sessions, headless/eval/harness runs)
        // are never wired here, so they correctly fall back to honest "no active chat
        // attached" text — see RoleManagerTool#setChatActivationCallback.
        if (toolRegistry != null) {
            CliTool registeredRoleTool = toolRegistry.get("role_manager");
            if (registeredRoleTool instanceof RoleManagerTool roleManagerTool) {
                roleManagerTool.setChatActivationCallback(this::applyRoleToChat);
            }
        }
    }

    /**
     * Routes a slash command to the appropriate handler.
     *
     * @param input the full command string including the leading /
     * @return false if the current REPL should stop (exit or start a fresh conversation)
     */
    public boolean handleSlashCommand(String input) {
        String[] parts = input.split("\\s+", 2);
        String cmd = parts[0].toLowerCase();
        String rest = parts.length > 1 ? parts[1] : "";

        switch (cmd) {
            case "/quit":
            case "/exit":
                return false;

            case "/hooks": {
                Path workDir = Paths.get(System.getProperty("user.dir"));
                ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService, workDir, toolRegistry);
                System.out.println(ai.kompile.cli.main.chat.hooks.HookCommands.execute(rest, context).getOutput());
                return true;
            }

            case "/resources":
                System.out.println(repl.configureResources(rest));
                return true;

            case "/resource-monitor":
                resourceMonitorCommand(rest);
                return true;

            case "/help":
                printHelp();
                return true;

            case "/auth":
                repl.handleAuthenticationCommand(rest);
                return true;

            case "/setup":
                runSetup();
                return true;

            case "/onboard":
                OnboardCommand.runWizardInChat(
                        Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize());
                return true;

            case "/explain":
                ExplainCommand.runInChat(rest,
                        Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize());
                return true;

            case "/install":
                System.out.println(repl.installHarness(rest));
                return true;

            case "/provider":
                if (localMode) {
                    repl.openModelProviderPicker(true);
                } else {
                    runSetup();
                }
                return true;

            case "/tools":
                if (localMode) {
                    listLocalTools();
                } else {
                    listTools();
                }
                return true;

            case "/subagents":
                listSubagents();
                return true;

            case "/subagent-config":
                repl.handleSubagentConfigCommand(rest);
                return true;

            case "/subagent-breakdown":
                System.out.println(SubagentBreakdown.command(rest));
                return true;

            case "/local-tools":
                listLocalTools();
                return true;

            case "/tool":
                if (localMode) {
                    invokeLocalTool(rest);
                } else {
                    invokeTool(rest);
                }
                return true;

            case "/local-tool":
                invokeLocalTool(rest);
                return true;

            case "/status":
                if ("context".equalsIgnoreCase(rest.strip())) {
                    // Compact, read-only inventory: do not run model capability/status probes.
                    Map<String, String> inventory = agenticLoop == null
                            ? Map.of("Context inventory", "Local loop unavailable; provider-owned context unattributed")
                            : agenticLoop.contextInventory();
                    System.out.println(ascii.panel("Context inventory", ascii.keyValueList(inventory),
                            AsciiRenderer.ROUNDED, "blue"));
                } else {
                    printStatus();
                }
                return true;

            case "/dashboard":
            case "/dashboard-summary":
            case "/dashboard-tools":
            case "/dashboard-judge":
            case "/dashboard-tests":
            case "/dashboard-disk":
            case "/dashboard-messages":
            case "/dashboard-crawl":
            case "/dashboard-graph":
            case "/dashboard-tokens":
            case "/dashboard-tasks":
            case "/dashboard-processes":
            case "/dashboard-timeline":
            case "/timeline":
                dashboardCommand(cmd, rest);
                return true;

            case "/title":
                handleTitle(rest);
                return true;

            case "/history":
                if (localMode) {
                    showTranscript();
                } else {
                    showHistory();
                }
                return true;

            case "/redraw":
                if (repl.getTui() != null) repl.getTui().requestFullRedraw();
                return true;

            case "/clear":
                repl.requestNewConversation();
                return false;

            case "/restart":
            case "/reset":
                return restartCurrentSession(cmd, rest);

            case "/reset-all":
                return restartAllActiveSessions(rest);

            case "/compact":
                handleCompact(rest);
                return true;

            case "/auto-compact":
                handleAutoCompact(rest);
                return true;

            case "/local-runtime":
                handleLocalRuntime(rest);
                return true;

            case "/rag":
                if (localMode) {
                    System.out.println(renderer.dim("RAG is not available in local mode. "
                            + "Connect to a kompile-app server for RAG support."));
                } else {
                    toggleRag(rest);
                }
                return true;

            case "/agents":
                if (localMode) {
                    listLocalAgents();
                } else {
                    listAgents();
                }
                return true;

            case "/local-agents":
                listLocalAgents();
                return true;

            case "/agent":
                if (localMode) {
                    switchLocalAgent(rest);
                } else {
                    switchAgent(rest);
                }
                return true;

            case "/local-agent":
                switchLocalAgent(rest);
                return true;

            case "/config":
                if (localMode) {
                    showLocalConfig();
                } else {
                    handleConfig(rest);
                }
                return true;

            case "/sessions":
                if (localMode) {
                    listConversations();
                } else {
                    listSessions();
                }
                return true;

            case "/ask":
                if (localMode) {
                    // Use the same asynchronous direct-chat dispatcher so input
                    // remains available for queued follow-up messages.
                    messageHandler.handleChatMessage(rest);
                } else {
                    messageHandler.streamAgentChat(rest);
                }
                return true;

            case "/agent-chat":
                if (localMode) {
                    messageHandler.handleChatMessage(rest);
                } else {
                    messageHandler.agenticChat(rest);
                }
                return true;

            case "/crawl":
                handleCrawlControl(rest);
                return true;

            case "/conversations":
                listConversations();
                return true;

            case "/transcript":
                showTranscript();
                return true;

            case "/btw":
                BtwCommand.run(renderer, repl.getChatConfig(), chatHistory,
                        repl.getWorkingDirectory(), rest);
                return true;

            case "/copy":
                copyLatestResponse(rest);
                return true;

            case "/memory":
                handleMemory(rest);
                return true;

            case "/gc":
                handleGc(rest);
                return true;

            case "/blob-store":
                handleBlobStore(rest);
                return true;

            case "/sources":
            case "/source":
                handleSources(rest);
                return true;

            case "/migrate":
                handleMigrate(rest);
                return true;

            case "/integrations":
            case "/integration":
                handleIntegrations(rest);
                return true;

            case "/extension":
            case "/extensions":
            case "/plugin":
            case "/plugins":
                handleExtension(rest);
                return true;

            case "/recall":
                handleRecall(rest);
                return true;

            case "/reminder":
                printReminderResult(ReminderManager.Scope.SESSION, rest);
                return true;

            case "/continue":
                if (repl.getContinueManager() == null) {
                    System.out.println(renderer.yellow("  /continue is unavailable in this session."));
                } else {
                    System.out.println(repl.getContinueManager().handleCommand(rest));
                }
                return true;

            case "/continue-trigger":
                if (repl.getContinueManager() == null) {
                    System.out.println(renderer.yellow(
                            "  /continue-trigger is unavailable in this session."));
                } else {
                    System.out.println(repl.getContinueManager().triggerCommand(rest));
                }
                return true;

            case "/reminder-global":
                printReminderResult(ReminderManager.Scope.PROJECT, rest);
                return true;

            case "/policy-enforce":
                printPolicyEnforceResult(ReminderManager.Scope.SESSION, rest);
                return true;

            case "/policy-enforce-global":
                printPolicyEnforceResult(ReminderManager.Scope.PROJECT, rest);
                return true;

            case "/permissions":
                handlePermissions(rest);
                return true;

            case "/todos":
                if (rest.isBlank()) {
                    showTodos();
                } else {
                    TodoWriteTool.UserEdit edit = TodoWriteTool.userEdit(rest, new ToolContext(sessionId, chatAgent(),
                            permissionService, repl.getWorkingDirectory(), toolRegistry));
                    System.out.println(edit.applied() ? edit.text() : renderer.yellow(edit.text()));
                    if (edit.applied()) showTodos();
                }
                return true;

            case "/todos-ongoing":
                showTodosFiltered("ongoing");
                return true;

            case "/todos-completed":
                showTodosFiltered("completed");
                return true;

            case "/todos-canceled":
                showTodosFiltered("canceled");
                return true;

            case "/progress-reports":
                showProgressReports(rest, false);
                return true;

            case "/progress-reports-subagents":
                showProgressReports(rest, true);
                return true;

            case "/plan":
                togglePlanMode(rest);
                return true;

            // Queue management commands
            case "/queue":
                queueManager.enqueueMessage(rest);
                return true;

            case "/queues":
                queueManager.listQueuedMessages();
                return true;

            case "/queue-send":
                if (rest.isBlank()) {
                    queueManager.sendNextQueuedMessage();
                } else {
                    queueManager.sendQueuedMessageById(rest.trim());
                }
                return true;

            case "/queue-send-all":
                queueManager.sendAllQueuedMessages();
                return true;

            case "/queue-remove":
                queueManager.removeQueuedMessage(rest.trim());
                return true;

            case "/queue-edit":
                queueManager.editQueuedMessage(rest);
                return true;

            case "/queue-move":
                queueManager.moveQueuedMessage(rest);
                return true;

            case "/queue-clear":
                queueManager.clearQueuedMessages();
                return true;

            case "/queue-status":
                queueManager.showQueueStatus();
                return true;

            case "/loop":
                handleLoop(LoopScope.SESSION, rest);
                return true;

            case "/loop-global":
                handleLoop(LoopScope.PROJECT, rest);
                return true;

            case "/loop-bounded":
                handleBoundedLoop(rest);
                return true;

            case "/loop-broadcast":
                handleBroadcastLoop(rest);
                return true;

            case "/message-broadcast":
                handleMessageBroadcast(rest);
                return true;

            // Background task management commands
            case "/jobs":
                listBackgroundTasks();
                return true;

            case "/jobs-remove":
                removeBackgroundTask(rest.trim());
                return true;

            case "/jobs-clear":
                clearCompletedBackgroundTasks();
                return true;

            // Process management & status bar commands
            case "/ui":
                repl.handleUiCommand(rest.trim());
                return true;
            case "/activity":
                if (!repl.handleProjectActivityCommand(rest.trim())) {
                    showProcessPanel();
                }
                return true;

            case "/processes":
                showProcessPanel();
                return true;

            case "/process-kill":
                killProcess(rest.trim());
                return true;

            case "/process-output":
                showProcessOutput(rest.trim());
                return true;

            case "/process-logs":
            case "/process-log":
                showProcessLogs(cmd, rest.trim());
                return true;

            case "/process-status":
                showProcessStatus(rest.trim());
                return true;

            case "/process-monitors":
                processMonitors(rest.trim());
                return true;

            case "/process-config":
                System.out.println(processManager.configureLimits(rest.trim()));
                return true;

            case "/process-enforcer":
                repl.handleCommandEnforcerCommand(CommandEnforcerCommands.Kind.PROCESS, rest);
                return true;

            case "/build-enforcer":
                repl.handleCommandEnforcerCommand(CommandEnforcerCommands.Kind.BUILD, rest);
                return true;

            case "/statusbar":
                toggleStatusBar();
                return true;

            case "/auto-dequeue":
                queueManager.toggleAutoDequeue();
                return true;

            case "/diffs":
                new ChatDiffsCommand(renderer).show(rest, sessionId, System.out::println);
                return true;

            case "/test-milestones":
                System.out.println(new TestMilestonesCommand(repl.getWorkingDirectory())
                        .show(rest, sessionId));
                return true;

            case "/cost":
                runCostReportInBackground(rest);
                return true;

            case "/usage": {
                String trimmedUsage = rest == null ? "" : rest.strip();
                if (trimmedUsage.equalsIgnoreCase("alarms")
                        || trimmedUsage.toLowerCase(Locale.ROOT).startsWith("alarms ")) {
                    String alarmArgs = trimmedUsage.length() <= "alarms".length()
                            ? "" : trimmedUsage.substring("alarms".length()).strip();
                    System.out.print(UsageAlarmsCommand.chatReport(alarmArgs));
                } else if (trimmedUsage.isBlank()) {
                    var usageReport = QuotaSampler.usageReport(repl.getChatConfig());
                    System.out.println(usageReport.text());
                    String providerName = repl.getChatConfig() == null ? null : repl.getChatConfig().getProvider();
                    String accountName = usageReport.reading() == null ? null : usageReport.reading().account();
                    String alarmLines = UsageAlarmsCommand.cachedWarningLinesForProvider(providerName, accountName);
                    if (!alarmLines.isEmpty()) {
                        System.out.println();
                        for (String line : alarmLines.split("\n")) {
                            System.out.println(renderer.yellow("  " + line));
                        }
                    }
                } else {
                    System.out.println("Usage: /usage [alarms [provider] [--refresh]] (shows the current provider's account allowance; use /cost for local token spend)");
                }
                return true;
            }

            case "/stats":
                if (rest.isBlank()) lifecycleManager.printSessionSummary();
                else if (rest.trim().equals("tools") || rest.trim().startsWith("tools ")) {
                    invokeLocalTool("insights " + toolStatsArguments(objectMapper, rest.trim().substring(5)));
                } else System.out.println("Usage: /stats [tools [tokens] [tool:NAME] [session:ID] [call:ID] [offset:N] [last 7 days]]");
                return true;

            case "/passthrough":
                lifecycleManager.launchPassthroughMode(rest.trim());
                return true;

            case "/resume":
                lifecycleManager.launchResumeTool(rest.trim());
                return true;

            case "/resume-all":
                lifecycleManager.launchResumeAll(rest.trim());
                return true;

            case "/mode":
                lifecycleManager.handleModeSwitch(rest.trim());
                return true;

            case "/menu":
                lifecycleManager.showMainMenu();
                return true;

            case "/skills":
                listSkills();
                return true;

            case "/roles":
                manageRoles();
                return true;

            case "/role":
                if (rest.isBlank()) {
                    showCurrentRole();
                } else {
                    assignRole(rest.trim());
                }
                return true;

            case "/workflow":
                // Team management, shared with the managed CLI-agent REPL. Distinct from
                // `/judge workflow`, which configures the enforcer's turn discipline.
                try (WorkflowWizard.TerminalConsole console = new WorkflowWizard.TerminalConsole()) {
                    WorkflowTeamCommand.run(rest, console, workingDirectoryOrDot(),
                            repl != null ? repl.getChatConfig() : null);
                }
                return true;

            case "/model":
                handleModelCommand(rest.trim());
                return true;

            case "/thinking":
                handleThinkingCommand(rest.trim());
                return true;

            case "/fast":
                handleFastModeCommand(rest.trim());
                return true;

            case "/ultracode":
                handleUltracodeCommand(rest.trim());
                return true;

            case "/mcp":
                handleMcpCommand(rest);
                return true;

            case "/acp":
                AcpSlashCommand.handle(rest, repl != null ? repl.getChatConfig() : null,
                        repl != null ? repl.getDirectClient() : null, System.out);
                return true;

            case "/eval":
                HarnessEvalGatewaySlashCommands.handleEval(rest,
                        repl != null ? repl.getWorkingDirectory() : Path.of("."), System.out);
                return true;

            case "/model-workflows": {
                var outcome = ai.kompile.cli.main.models.ModelWorkflowService.handleSlashCommand(
                        rest,
                        ai.kompile.cli.common.KompileHome.homeDirectory().toPath().toAbsolutePath().normalize(),
                        ai.kompile.cli.common.KompileHome.installDirectory().toPath().toAbsolutePath().normalize());
                System.out.println(outcome.text());
                return true;
            }

            case "/perf":
                HarnessEvalGatewaySlashCommands.handlePerf(rest, System.out);
                return true;

            case "/gateway":
            case "/guardrails":
                HarnessEvalGatewaySlashCommands.handleGateway(rest,
                        repl != null ? repl.getWorkingDirectory() : Path.of("."),
                        agenticLoop != null ? agenticLoop::getToolGatewayInterceptor : null,
                        agenticLoop != null ? agenticLoop::reloadToolGateway : null,
                        ToolGatewayWizard::run,
                        System.out);
                return true;

            case "/enforce":
            case "/enforcer":
                handleJudgeCommand(rest.trim());
                return true;

            case "/judge":
                handleJudgeCommand(rest.trim());
                return true;

            case "/judge-global":
                handleJudgeGlobal(rest.trim());
                return true;

            case "/direction":
                handleJudgeCommand("direction" + (rest.isBlank() ? "" : " " + rest.trim()));
                return true;

            case "/deflection":
                handleDeflectionCommand(rest.trim());
                return true;

            case "/forward":
                forwardCommandToAgent(rest.trim());
                return true;

            // Multimodal attachment commands
            case "/image":
                handleAttachImage(rest.trim());
                return true;

            case "/file":
                handleAttachFile(rest.trim());
                return true;

            case "/attach":
                if (rest.isBlank()) {
                    showPendingAttachments();
                } else {
                    handleAttachFile(rest.trim());
                }
                return true;

            case "/attachments":
                showPendingAttachments();
                return true;

            default:
                // Check if it's a skill invocation (e.g. /commit, /review).
                SkillRegistry.SkillInvocation invocation =
                        skillRegistry.resolveInvocation(input).orElse(null);
                if (invocation != null) {
                    executeSkill(invocation);
                    return true;
                }
                System.out.println("Unknown command: " + cmd + ". Type /help for available commands.");
                return true;
        }
    }

    // ========================================================================
    // Crawl run controls
    // ========================================================================

    private void handleCrawlControl(String args) {
        AgentRunController controller = repl.getRunController();
        if (controller == null) {
            System.out.println(renderer.dim("/crawl is available only in the production crawl profile."));
            return;
        }
        String op = args.isBlank() ? "status" : args.trim().split("\\s+")[0].toLowerCase(Locale.ROOT);
        CrawlRunStore store = repl.getCrawlRunStore();
        switch (op) {
            case "pause" -> { controller.pause(); if (store != null) store.event("paused", "operator"); }
            case "resume", "continue" -> { controller.resume(); if (store != null) store.event("resumed", "operator"); }
            case "step" -> { controller.stepOnce(); if (store != null) store.event("step_requested", "operator"); }
            case "approve", "allow" -> { controller.approveOnce(); if (store != null) store.event("approved", "next mutation"); }
            case "stop", "cancel" -> { controller.stop(); if (store != null) store.event("stopped", "operator"); }
            case "events" -> {
                if (store == null) { System.out.println(renderer.dim("No crawl run store is attached.")); return; }
                try { store.readEvents().forEach(System.out::println); }
                catch (Exception e) { System.out.println(renderer.yellow("Unable to read crawl events: " + e.getMessage())); }
                return;
            }
            case "help" -> {
                System.out.println("/crawl pause|resume|step|approve|stop|status|events");
                return;
            }
            case "status" -> { /* render below */ }
            default -> {
                System.out.println(renderer.yellow("Unknown /crawl control: " + op));
                System.out.println(renderer.dim("Use /crawl pause|resume|step|approve|stop|status|events"));
                return;
            }
        }
        AgentRunController.Snapshot snapshot = controller.snapshot();
        System.out.println(renderer.cyan("  Crawl run: " + snapshot.state())
                + renderer.dim(" mode=" + snapshot.mode()
                + " completed=" + snapshot.completedSteps()
                + " tools=" + snapshot.toolCalls()
                + " approval=" + snapshot.approvalPending()));
        if (store != null) store.checkpoint(controller, "operator_" + op);
    }

    private enum LoopScope {
        SESSION("/loop", "Session", "session"),
        PROJECT("/loop-global", "Project-global", "project-global");

        private final String command;
        private final String heading;
        private final String label;

        LoopScope(String command, String heading, String label) {
            this.command = command;
            this.heading = heading;
            this.label = label;
        }
    }

    private void handleLoop(LoopScope scope, String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        if (input.isEmpty() || input.equalsIgnoreCase("list")
                || input.equalsIgnoreCase("status")) {
            listLoops(scope);
            return;
        }

        String[] operation = input.split("\\s+", 2);
        String command = operation[0].toLowerCase(Locale.ROOT);
        String rest = operation.length > 1 ? operation[1].strip() : "";
        switch (command) {
            case "add" -> addLoop(scope, rest);
            case "pause" -> updateLoop(scope, "pause", rest);
            case "resume" -> updateLoop(scope, "resume", rest);
            case "remove", "delete", "stop" -> updateLoop(scope, "remove", rest);
            case "run", "now" -> updateLoop(scope, "run", rest);
            case "clear" -> clearLoops(scope, rest);
            default -> addLoop(scope, input); // Claude-style shorthand: /loop 5m prompt
        }
    }

    private void addLoop(LoopScope scope, String arguments) {
        String schedule;
        String prompt;
        if (arguments.startsWith("cron ")) {
            String cronAndPrompt = arguments.substring(5).strip();
            int separator = cronAndPrompt.indexOf(" -- ");
            if (separator < 0) {
                printLoopUsage(scope);
                return;
            }
            schedule = cronAndPrompt.substring(0, separator).strip();
            prompt = cronAndPrompt.substring(separator + 4).strip();
        } else {
            String[] parts = arguments.split("\\s+", 2);
            if (parts.length < 2) {
                printLoopUsage(scope);
                return;
            }
            schedule = parts[0];
            prompt = parts[1].strip();
        }

        ScheduledLoopManager.ScheduledLoop loop =
                loopManager(scope).create(schedule, prompt);
        if (loop == null) {
            System.out.println(renderer.red("Invalid loop schedule or empty prompt."));
            printLoopUsage(scope);
            return;
        }
        System.out.println(renderer.green(
                        "✓ Scheduled " + scope.label + " loop [")
                + loop.getId() + renderer.green("] ") + loop.getFormattedInterval());
        System.out.println(renderer.dim("  " + prompt));
    }

    private void updateLoop(LoopScope scope, String operation, String id) {
        if (id == null || id.isBlank()) {
            printLoopUsage(scope);
            return;
        }
        ScheduledLoopManager loops = loopManager(scope);
        boolean changed = switch (operation) {
            case "pause" -> loops.pause(id);
            case "resume" -> loops.resume(id);
            case "remove" -> loops.remove(id);
            case "run" -> loops.runNow(id);
            default -> false;
        };
        if (changed) {
            String label = switch (operation) {
                case "pause" -> "paused";
                case "resume" -> "resumed";
                case "remove" -> "removed";
                case "run" -> "started";
                default -> operation;
            };
            System.out.println(renderer.green(
                    "✓ " + scope.heading + " loop " + label + ": ") + id);
        } else {
            System.out.println(renderer.red(
                    scope.heading + " loop not found or invalid state: ") + id);
        }
    }

    private void clearLoops(LoopScope scope, String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            printLoopUsage(scope);
            return;
        }
        int cleared = loopManager(scope).clear();
        System.out.println(renderer.green("✓ Cleared " + cleared + " " + scope.label
                + " scheduled loop" + (cleared == 1 ? "." : "s.")));
    }

    private void listLoops(LoopScope scope) {
        List<ScheduledLoopManager.ScheduledLoop> loops = loopManager(scope).list();
        if (loops.isEmpty()) {
            System.out.println(renderer.dim("No " + scope.label + " scheduled loops."));
            printLoopUsage(scope);
            return;
        }
        System.out.println(ascii.sectionHeader(scope.heading + " Scheduled Loops"));
        for (ScheduledLoopManager.ScheduledLoop loop : loops) {
            System.out.println("  " + ScheduledLoopManager.formatLoop(loop));
        }
        if (scope == LoopScope.SESSION) {
            System.out.println(renderer.dim(
                    "  Follows this conversation across resume; runs while this chat is open."));
        } else {
            System.out.println(renderer.dim(
                    "  Shared by this project; loaded whenever a project chat opens."));
        }
    }

    private ScheduledLoopManager loopManager(LoopScope scope) {
        return scope == LoopScope.SESSION
                ? repl.getScheduledLoopManager()
                : repl.getGlobalScheduledLoopManager();
    }

    private void printLoopUsage(LoopScope scope) {
        System.out.println(renderer.dim("  " + scope.command + " add <5m|2h30m> <prompt>"));
        System.out.println(renderer.dim("  " + scope.command
                + " add cron <min hour dom mon dow> -- <prompt>"));
        System.out.println(renderer.dim("  " + scope.command
                + " list | clear | pause <id> | resume <id> | run <id> | remove <id>"));
    }

    // ========================================================================
    // Bounded loops (/loop-bounded) — a /loop that stops by itself
    // ========================================================================

    private void handleBoundedLoop(String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        if (input.isEmpty() || input.equalsIgnoreCase("list")
                || input.equalsIgnoreCase("status")) {
            listBoundedLoops();
            return;
        }

        String[] operation = input.split("\\s+", 2);
        String command = operation[0].toLowerCase(Locale.ROOT);
        String rest = operation.length > 1 ? operation[1].strip() : "";
        switch (command) {
            case "add" -> addBoundedLoop(rest);
            case "pause" -> updateBoundedLoop("pause", rest);
            case "resume" -> updateBoundedLoop("resume", rest);
            case "remove", "delete", "stop" -> updateBoundedLoop("remove", rest);
            case "run", "now" -> updateBoundedLoop("run", rest);
            case "clear" -> clearBoundedLoops(rest);
            default -> addBoundedLoop(input); // shorthand: /loop-bounded 5m 10 prompt
        }
    }

    private void addBoundedLoop(String arguments) {
        // <interval> <bound> <prompt>; bound is a bare count ("10") or duration ("1h")
        String[] parts = arguments.split("\\s+", 3);
        if (parts.length < 3) {
            printBoundedLoopUsage();
            return;
        }
        String interval = parts[0];
        String bound = parts[1];
        String prompt = parts[2].strip();

        BoundedLoopManager.BoundedLoop loop =
                repl.getBoundedLoopManager().create(interval, bound, prompt);
        if (loop == null) {
            System.out.println(renderer.red("Invalid loop interval, bound, or empty prompt."));
            printBoundedLoopUsage();
            return;
        }
        System.out.println(renderer.green("✓ Bounded loop [") + loop.getId()
                + renderer.green("] every ") + loop.getFormattedInterval()
                + " " + loop.getFormattedBound());
        System.out.println(renderer.dim("  " + prompt));
        System.out.println(renderer.dim("  " + loop.getFormattedRemaining()));
    }

    private void updateBoundedLoop(String operation, String id) {
        if (id == null || id.isBlank()) {
            printBoundedLoopUsage();
            return;
        }
        BoundedLoopManager loops = repl.getBoundedLoopManager();
        boolean changed = switch (operation) {
            case "pause" -> loops.pause(id);
            case "resume" -> loops.resume(id);
            case "remove" -> loops.remove(id);
            case "run" -> loops.runNow(id);
            default -> false;
        };
        if (changed) {
            String label = switch (operation) {
                case "pause" -> "paused";
                case "resume" -> "resumed";
                case "remove" -> "removed";
                case "run" -> "started";
                default -> operation;
            };
            System.out.println(renderer.green("✓ Bounded loop " + label + ": ") + id);
        } else {
            System.out.println(renderer.red("Bounded loop not found or invalid state: ") + id);
        }
    }

    private void clearBoundedLoops(String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            printBoundedLoopUsage();
            return;
        }
        int cleared = repl.getBoundedLoopManager().clear();
        System.out.println(renderer.green("✓ Cleared " + cleared + " bounded loop"
                + (cleared == 1 ? "." : "s.")));
    }

    private void listBoundedLoops() {
        List<BoundedLoopManager.BoundedLoop> loops = repl.getBoundedLoopManager().list();
        if (loops.isEmpty()) {
            System.out.println(renderer.dim("No bounded loops."));
            printBoundedLoopUsage();
            return;
        }
        System.out.println(ascii.sectionHeader("Bounded Loops"));
        for (BoundedLoopManager.BoundedLoop loop : loops) {
            System.out.println("  " + BoundedLoopManager.formatBoundedLoop(loop));
        }
        System.out.println(renderer.dim(
                "  Runs only for its bound (count or duration), then stops by itself;"));
        System.out.println(renderer.dim(
                "  scoped to this conversation and shown with ✓ when it completes."));
    }

    private void printBoundedLoopUsage() {
        System.out.println(renderer.dim("  /loop-bounded add <5m|2h30m> <10|1h> <prompt>"));
        System.out.println(renderer.dim("  bound: a number = that many fires; a duration = total run time"));
        System.out.println(renderer.dim("  /loop-bounded list | clear | pause <id> | resume <id>"
                + " | run <id> | remove <id>"));
    }

    // ========================================================================
    // Agent broadcasts (/message-broadcast, /loop-broadcast) — messages to
    // every other active agent on this machine via the edit-coordinator bus
    // ========================================================================

    private void handleMessageBroadcast(String arguments) {
        String message = arguments == null ? "" : arguments.strip();
        if (message.isEmpty()) {
            System.out.println(renderer.dim("  /message-broadcast <message>"));
            System.out.println(renderer.dim(
                    "  Queue a message for every other active agent on this machine"));
            return;
        }
        try {
            List<CoordinationMessage> delivered = repl.broadcastToAgents(message);
            if (delivered.isEmpty()) {
                System.out.println(renderer.yellow(
                        "No other active agents to receive the broadcast."));
                return;
            }
            System.out.println(renderer.green("✓ Broadcast queued for ") + delivered.size()
                    + " agent" + (delivered.size() == 1 ? "" : "s")
                    + renderer.dim(" (" + delivered.stream()
                    .map(CoordinationMessage::getTargetSessionId)
                    .collect(Collectors.joining(", ")) + ")"));
            System.out.println(renderer.dim("  " + message));
        } catch (IllegalArgumentException invalid) {
            System.out.println(renderer.red("Broadcast failed: ") + invalid.getMessage());
        }
    }

    private void handleBroadcastLoop(String arguments) {
        String input = arguments == null ? "" : arguments.strip();
        if (input.isEmpty() || input.equalsIgnoreCase("list")
                || input.equalsIgnoreCase("status")) {
            listBroadcastLoops();
            return;
        }

        String[] operation = input.split("\\s+", 2);
        String command = operation[0].toLowerCase(Locale.ROOT);
        String rest = operation.length > 1 ? operation[1].strip() : "";
        switch (command) {
            case "add" -> addBroadcastLoop(rest);
            case "pause" -> updateBroadcastLoop("pause", rest);
            case "resume" -> updateBroadcastLoop("resume", rest);
            case "remove", "delete", "stop" -> updateBroadcastLoop("remove", rest);
            case "run", "now" -> updateBroadcastLoop("run", rest);
            case "clear" -> clearBroadcastLoops(rest);
            default -> addBroadcastLoop(input); // shorthand: /loop-broadcast 5m message
        }
    }

    private void addBroadcastLoop(String arguments) {
        String schedule;
        String message;
        if (arguments.startsWith("cron ")) {
            String cronAndMessage = arguments.substring(5).strip();
            int separator = cronAndMessage.indexOf(" -- ");
            if (separator < 0) {
                printBroadcastLoopUsage();
                return;
            }
            schedule = cronAndMessage.substring(0, separator).strip();
            message = cronAndMessage.substring(separator + 4).strip();
        } else {
            String[] parts = arguments.split("\\s+", 2);
            if (parts.length < 2) {
                printBroadcastLoopUsage();
                return;
            }
            schedule = parts[0];
            message = parts[1].strip();
        }

        ScheduledLoopManager.ScheduledLoop loop =
                repl.getBroadcastLoopManager().create(schedule, message);
        if (loop == null) {
            System.out.println(renderer.red("Invalid loop schedule or empty message."));
            printBroadcastLoopUsage();
            return;
        }
        System.out.println(renderer.green("✓ Scheduled broadcast loop [") + loop.getId()
                + renderer.green("] ") + loop.getFormattedInterval());
        System.out.println(renderer.dim("  " + message));
    }

    private void updateBroadcastLoop(String operation, String id) {
        if (id == null || id.isBlank()) {
            printBroadcastLoopUsage();
            return;
        }
        ScheduledLoopManager loops = repl.getBroadcastLoopManager();
        boolean changed = switch (operation) {
            case "pause" -> loops.pause(id);
            case "resume" -> loops.resume(id);
            case "remove" -> loops.remove(id);
            case "run" -> loops.runNow(id);
            default -> false;
        };
        if (changed) {
            String label = switch (operation) {
                case "pause" -> "paused";
                case "resume" -> "resumed";
                case "remove" -> "removed";
                case "run" -> "started";
                default -> operation;
            };
            System.out.println(renderer.green(
                    "✓ Broadcast loop " + label + ": ") + id);
        } else {
            System.out.println(renderer.red(
                    "Broadcast loop not found or invalid state: ") + id);
        }
    }

    private void clearBroadcastLoops(String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            printBroadcastLoopUsage();
            return;
        }
        int cleared = repl.getBroadcastLoopManager().clear();
        System.out.println(renderer.green("✓ Cleared " + cleared + " broadcast loop"
                + (cleared == 1 ? "." : "s.")));
    }

    private void listBroadcastLoops() {
        List<ScheduledLoopManager.ScheduledLoop> loops =
                repl.getBroadcastLoopManager().list();
        if (loops.isEmpty()) {
            System.out.println(renderer.dim("No broadcast loops."));
            printBroadcastLoopUsage();
            return;
        }
        System.out.println(ascii.sectionHeader("Broadcast Loops"));
        for (ScheduledLoopManager.ScheduledLoop loop : loops) {
            System.out.println("  " + ScheduledLoopManager.formatLoop(loop));
        }
        System.out.println(renderer.dim(
                "  Each fire sends the message to every other active agent on this"));
        System.out.println(renderer.dim(
                "  machine via the edit-coordinator mailbox; scoped to this conversation."));
    }

    private void printBroadcastLoopUsage() {
        System.out.println(renderer.dim("  /loop-broadcast add <5m|2h30m> <message>"));
        System.out.println(renderer.dim("  /loop-broadcast add cron <min hour dom mon dow> -- <message>"));
        System.out.println(renderer.dim("  /loop-broadcast list | clear | pause <id> | resume <id>"
                + " | run <id> | remove <id>"));
    }

    // ========================================================================
    // Help
    // ========================================================================

    private void printReminderResult(ReminderManager.Scope scope, String arguments) {
        System.out.println(reminderManager.handleCommand(scope, arguments));
    }

    private void printPolicyEnforceResult(ReminderManager.Scope scope, String arguments) {
        PolicyEnforceManager policy = repl.getPolicyEnforceManager();
        if (policy == null) {
            System.out.println(renderer.yellow("  Policy enforcement starts with the interactive chat; "
                    + "it is unavailable in this session."));
            return;
        }
        if (arguments == null || arguments.isBlank()) {
            repl.openPolicyEnforceWizard(scope); // shows status when there is no terminal
            return;
        }
        System.out.println(policy.handleCommand(scope, arguments));
    }

    private boolean restartCurrentSession(String command, String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            System.out.println(renderer.dim("  Usage: " + command));
            return true;
        }

        SessionRestartLauncher.LaunchResult result =
                SessionRestartLauncher.restartCurrentSession(sessionId, repl.getWorkingDirectory());
        if (!result.started()) {
            System.out.println(renderer.red("  Could not restart this session: " + result.error()));
            return true;
        }

        chatHistory.logSystem("Session restart requested; a fresh process will resume this transcript in place.");
        System.out.println(renderer.cyan("  Restarting this session in the current terminal..."));
        return false;
    }

    private boolean restartAllActiveSessions(String arguments) {
        if (arguments != null && !arguments.isBlank()) {
            System.out.println(renderer.dim("  Usage: /reset-all"));
            return true;
        }

        SessionRestartLauncher.RestartAllResult result =
                SessionRestartLauncher.restartAllActiveSessions(
                        sessionId, repl.getWorkingDirectory());
        printRestartAllResult(result);
        if (!result.currentSessionRestarted()) {
            System.out.println(renderer.yellow(
                    "  This session stayed open because its replacement could not be started."));
            return true;
        }

        chatHistory.logSystem("All active sessions reset requested; started replacements for "
                + result.replacementsStarted() + " of " + result.activeSessions() + " sessions.");
        return false;
    }

    private void printRestartAllResult(SessionRestartLauncher.RestartAllResult result) {
        if (result.activeSessions() == 0) {
            System.out.println(renderer.dim("  No active sessions were found."));
            return;
        }
        System.out.println(renderer.cyan("  Started replacements for "
                + result.replacementsStarted() + " of " + result.activeSessions()
                + " active session" + (result.activeSessions() == 1 ? "" : "s") + "."));
        for (SessionRestartLauncher.RestartFailure failure : result.failures()) {
            System.out.println(renderer.yellow("  " + failure.sessionId() + ": " + failure.error()));
        }
    }

    private void printHelp() {
        StringBuilder body = new StringBuilder();

        if (localMode) {
            body.append(renderer.bold(renderer.cyan("Chat"))).append("\n");
            body.append("  ").append(renderer.cyan("<text>")).append("              Send a message (agentic tool loop)\n");
            body.append("  ").append(renderer.cyan("/agent-chat <text>")).append("  Same as above (explicit)\n");
            body.append("  ").append(renderer.cyan("/btw <question>")).append("     Side question answered outside the conversation\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Tools & Agents"))).append("\n");
            body.append("  ").append(renderer.cyan("/tools")).append("              List local CLI tools\n");
            body.append("  ").append(renderer.cyan("/tool")).append(" name [json]   Invoke a tool directly\n");
            body.append("  ").append(renderer.cyan("/subagents")).append("          List available subagents for delegation\n");
            body.append("  ").append(renderer.cyan("/agents")).append("             List local agent types\n");
            body.append("  ").append(renderer.cyan("/agent")).append(" name         Switch agent type\n");
            body.append("  ").append(renderer.cyan("/model")).append(" [name]       Choose model and thinking/effort (/auth switches vendors)\n");
            body.append("  ").append(renderer.cyan("/model ladder")).append("     Failover wizard (alias: /model failover; status is explicit)\n");
            body.append("  ").append(renderer.cyan("/thinking")).append(" [value|default|status]  Configure supported reasoning effort\n");
            if (repl.getChatConfig() != null && repl.getChatConfig().supportsFastMode()) {
                body.append("  ").append(renderer.cyan("/fast")).append(" [on|off|status]  Toggle premium fast mode\n");
            }
            if (repl.getChatConfig() != null && repl.getChatConfig().supportsUltracode()) {
                body.append("  ").append(renderer.cyan("/ultracode")).append(" [on|off|status]  Toggle Claude Code ultracode workflows\n");
            }
            if (repl.getChatConfig() != null && repl.getChatConfig().isClaudeCliNative()) {
                body.append("  ").append(renderer.cyan("/mcp")).append(" [reconnect]    Show or restart this session's MCP servers\n");
            }
            body.append("  ").append(renderer.cyan("/permissions")).append("        View or set tool permissions\n");
            body.append("  ").append(renderer.cyan("/todos")).append("              Show the session task list\n");
            body.append("  ").append(renderer.cyan("/progress-reports")).append(" [n]  Show the last n agent progress reports (default 1)\n");
            body.append("  ").append(renderer.cyan("/progress-reports-subagents")).append(" [n]  Show only subagent progress reports\n");
            body.append("  ").append(renderer.cyan("/plan")).append(" [on|off]       Toggle planning mode (plan → approve → execute)\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Navigation"))).append("\n");
            body.append("  ").append(renderer.cyan("/menu")).append("               Main menu (chat, passthrough, resume, setup)\n");
            body.append("  ").append(renderer.cyan("/passthrough [agent]")).append("  Launch external CLI agent\n");
            body.append("  ").append(renderer.cyan("/install [agent]")).append("      Install an agent CLI (claude, codex, opencode, agy)\n");
            body.append("  ").append(renderer.cyan("/extension [cmd]")).append("      List, inspect, install (dir/.zip/URL), or remove extensions\n");
            body.append("  ").append(renderer.cyan("/resume")).append("               Browse & resume conversations\n");
            body.append("  ").append(renderer.cyan("/resume-all [options]")).append(" Restore recent exited/crashed conversations\n");
            body.append("  ").append(renderer.cyan("/mode <mode>")).append("          Switch mode (standard/passthrough/plan)\n");
            body.append("  ").append(renderer.cyan("/auth")).append("               Choose vendor, auth route, credential, then model\n");
            body.append("  ").append(renderer.cyan("/auth list|session|global")).append("  Manage credential scope/accounts\n");
            body.append("  ").append(renderer.cyan("/provider")).append("           Alias for /auth\n");
            body.append("  ").append(renderer.cyan("/setup")).append("              Reconfigure provider/runtime\n");
            body.append("  ").append(renderer.cyan("/onboard")).append("            Guided onboarding wizard (harnesses, subagents, imports, peers)\n");
            body.append("  ").append(renderer.cyan("/explain [section]")).append("  Overview of everything installed and configured\n");
            body.append("  ").append(renderer.cyan("/sources [cmd]")).append("      Manage unified harness sources (peers, blob stores, local dirs, harnesses)\n");
            body.append("  ").append(renderer.cyan("/migrate [args]")).append("     Migrate memories, transcripts & components between peers (wizard when bare)\n");
            body.append("  ").append(renderer.cyan("/clear")).append("              Start a new conversation in this process\n");
            body.append("  ").append(renderer.cyan("/reset")).append("              Restart this session in a new process\n");
            body.append("  ").append(renderer.cyan("/reset-all")).append("          Restart every active CLI chat session\n");
            body.append("  ").append(renderer.cyan("/restart")).append("            Alias for /reset\n");
            body.append("  ").append(renderer.cyan("/title [text]")).append("       Show or change the session title\n");
            body.append("  ").append(renderer.cyan("/dashboard [cmd|topic]")).append("   Session summary + report discovery; refresh/show/hide/status\n");
            body.append("  ").append(renderer.cyan("/dashboard <topic>")).append("   summary/tools/judge/tests/disk/messages/crawl/graph/tokens/tasks/processes\n");
            body.append("  ").append(renderer.cyan("/timeline [filters]")).append("  Session activity timeline (alias: /dashboard-timeline)\n");
            body.append("  ").append(renderer.cyan("/timeline next|inspect:ID|follow|stop")).append("  Page, inspect, or follow retained events\n");
            body.append("  ").append(renderer.cyan("/dashboard-timeline tokens [from:|to:|last N days]")).append("  Project token usage over time, per model (default last 7 days)\n");
            body.append("  ").append(renderer.cyan("/judge")).append(" [cmd]         Judge control, policy, direction, and global switch\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Message Queue"))).append("\n");
            body.append("  ").append(renderer.cyan("/queue <text>")).append("       Add a message to the queue\n");
            body.append("  ").append(renderer.cyan("/queues")).append("               List queued messages\n");
            body.append("  ").append(renderer.cyan("/queue-send")).append("           Send the next queued message\n");
            body.append("  ").append(renderer.cyan("/queue-send <id>")).append("      Send a specific queued message\n");
            body.append("  ").append(renderer.cyan("/queue-send-all")).append("       Send all queued messages\n");
            body.append("  ").append(renderer.cyan("/queue-remove <id>")).append("    Remove a message from the queue\n");
            body.append("  ").append(renderer.cyan("/queue-edit <id> <text>")).append("Edit a queued message\n");
            body.append("  ").append(renderer.cyan("/queue-move <id> <n>")).append("   Reorder a queued message\n");
            body.append("  ").append(renderer.cyan("/queue-clear")).append("          Clear all queued messages\n");
            body.append("  ").append(renderer.cyan("/queue-status")).append("         Show queue status\n");
            body.append("  ").append(renderer.cyan("/loop add <time> <text>")).append("Schedule a session recurring task\n");
            body.append("  ").append(renderer.cyan("/loop-global add <time> <text>")).append("Schedule a project-global task\n");
            body.append("  ").append(renderer.cyan("/loop[-global] list|clear")).append(" List/clear/pause/resume/run/remove schedules\n");
            body.append("  ").append(renderer.cyan("/message-broadcast <text>")).append("   Queue a message for every other active agent\n");
            body.append("  ").append(renderer.cyan("/loop-broadcast add <time> <text>")).append("Recurring broadcast to all active agents\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Hotkeys & Background"))).append("\n");
            body.append("  ").append(renderer.cyan("Escape")).append("              Cancel main LLM/tool operation (not subagents)\n");
            body.append("  ").append(renderer.cyan("Ctrl+B")).append("              Background active subagent invocation\n");
            body.append("  ").append(renderer.cyan("Ctrl+X P")).append("            Toggle planning mode\n");
            body.append("  ").append(renderer.cyan("Ctrl+X T")).append("            Show session task list (todos)\n");
            body.append("  ").append(renderer.cyan("Ctrl+X A")).append("            Cycle agent (coder/planner)\n");
            body.append("  ").append(renderer.cyan("/jobs")).append("               List background tasks\n");
            body.append("  ").append(renderer.cyan("/jobs-remove <id>")).append("   Remove a completed task\n");
            body.append("  ").append(renderer.cyan("/jobs-clear")).append("         Clear all completed tasks\n");
            body.append("  ").append(renderer.cyan("/activity agents")).append("     Open live project-agent activity\n");
            body.append("  ").append(renderer.cyan("/resource-monitor")).append("     Live per-chat CPU/RSS/GPU and managed subprocess controls\n");
            body.append("  ").append(renderer.cyan("/resources help")).append("     Configure resource rules and preview admission classes\n");
            body.append("  ").append(renderer.cyan("/processes")).append("          Show processes, monitors & subagents panel\n");
            body.append("  ").append(renderer.cyan("/process-kill <id>")).append("  Kill a running process\n");
            body.append("  ").append(renderer.cyan("/process-output <id>")).append("View process output\n");
            body.append("  ").append(renderer.cyan("/process-status <id>")).append("Show process or watcher status\n");
            body.append("  ").append(renderer.cyan("/statusbar")).append("          Toggle status bar on/off\n");
            body.append("  ").append(renderer.cyan("/process-monitors")).append("   List process completion monitors\n");
            body.append("  ").append(renderer.cyan("/process-config")).append("     Process timeouts & limits (session, or global)\n");

            body.append("  ").append(renderer.cyan("/auto-dequeue")).append("       Toggle auto-send queued messages\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Attachments"))).append("\n");
            body.append("  ").append(renderer.cyan("/image <path>")).append("       Attach an image (PNG, JPEG, GIF, WebP)\n");
            body.append("  ").append(renderer.cyan("/file <path>")).append("        Attach a file (image or text)\n");
            body.append("  ").append(renderer.cyan("/attach [path]")).append("      Attach a file or show pending attachments\n");
            body.append("  ").append(renderer.cyan("/attachments")).append("        List pending attachments\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Skills"))).append("\n");
            body.append("  ").append(renderer.cyan("/skills")).append("             List all available skills\n");
            body.append("  ").append(renderer.cyan("/<skill> [args]")).append("     Run a skill (e.g. /commit, /review, /fix)\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Roles"))).append("\n");
            body.append("  ").append(renderer.cyan("/roles")).append("              Open role management wizard\n");
            body.append("  ").append(renderer.cyan("/role")).append("               Show current active role\n");
            body.append("  ").append(renderer.cyan("/role <name>")).append("        Assign a role to the current agent\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Workflow"))).append("\n");
            body.append("  ").append(renderer.cyan("/workflow")).append("            Show the active team, its gates, and participant models\n");
            body.append("  ").append(renderer.cyan("/workflow approve [gate]")).append(" Approve the next gate, or a named one\n");
            body.append("  ").append(renderer.cyan("/workflow models [name]")).append(" Review a team's participant models\n");
            body.append("  ").append(renderer.cyan("/workflow model <p>")).append("  Change one participant's model\n");
            body.append("  ").append(renderer.cyan("/workflow create")).append("     Create a team from a template or step by step\n");
            body.append("  ").append(renderer.cyan("/workflow list")).append("      List saved teams with their models\n");
            body.append("  ").append(renderer.cyan("/workflow delete <name>")).append(" Remove a saved workflow\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Context"))).append("\n");
            body.append("  ").append(renderer.cyan("/reminder [text]")).append("    List/add/clear; 'interval <n|off>' sets cadence\n");
            body.append("  ").append(renderer.cyan("/reminder-global [text]")).append("Project reminders; optional interval override\n");
            body.append("  ").append(renderer.cyan("/policy-enforce [item]")).append(" Wizard: policy items, trigger, auditor model; interrupt on drift\n");
            body.append("  ").append(renderer.cyan("/policy-enforce-global")).append(" Project policy items, trigger and auditor\n");
            body.append("  ").append(renderer.cyan("/continue [on|off]")).append("  Auto-reply to agent questions ('Proceed?'); configurable\n");
            body.append("  ").append(renderer.cyan("/continue-trigger")).append("  Manage the /continue trigger keywords (same config)\n");
            body.append("  ").append(renderer.cyan("/compact [focus]")).append("    LLM-summarize conversation, freeing context\n");
            body.append("  ").append(renderer.cyan("/auto-compact ...")).append("   Configure automatic model-aware compaction\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("General"))).append("\n");
            body.append("  ").append(renderer.cyan("/cost [7d|today|session|turns] [models|vendors|accounts] [quota]")).append("  Model requests, dollar cost and quota share (default 24h, this project; turns models = each message split by model)\n");
            body.append("  ").append(renderer.cyan("/usage")).append("              Vendor account credits, allowances and resets\n");
            body.append("  ").append(renderer.cyan("/stats [tools …]")).append("    Session stats; tool tokens + session/call drill-down\n");
            body.append("  ").append(renderer.cyan("/diffs [count]")).append("     Recent session diffs, newest first (default 20; 1–100)\n");
            body.append("  ").append(renderer.cyan("/test-milestones")).append("   Session test milestones: auto capture + agent records\n");
            body.append("  ").append(renderer.cyan("/eval [cmd]")).append("        Evaluation suites & run reports (list/report/show/inspect/create/compare/trend)\n");
            body.append("  ").append(renderer.cyan("/perf [cmd]")).append("        Performance harness leaderboard & recommendations (report/recommend/config/stats)\n");
            body.append("  ").append(renderer.cyan("/gateway [cmd]")).append("     Tool Gateway & command guardrails (status/rules/reload/setup; alias: /guardrails)\n");
            body.append("  ").append(renderer.cyan("/copy")).append("              Copy latest assistant response\n");
            body.append("  ").append(renderer.cyan("/subagent-config")).append("     Subagent concurrency, model-ban and failover settings wizard\n");
            body.append("  ").append(renderer.cyan("/subagent-breakdown")).append("  Where a subagent's tokens came from (startup, skills, tool loads, results)\n");
            body.append("  ").append(renderer.cyan("/ui")).append("                 Display wizard: layout, sidebar and inline content\n");
            body.append("  ").append(renderer.cyan("/redraw")).append("             Repaint the TUI without clearing the conversation\n");
            body.append("  ").append(renderer.cyan("/help")).append("               This help message\n");
            body.append("  ").append(renderer.cyan("/quit")).append("               Exit the chat");
        } else {
            body.append(renderer.bold(renderer.cyan("Chat Commands"))).append("\n");
            body.append("  ").append(renderer.cyan("<text>")).append("              Send a message (inline RAG chat)\n");
            body.append("  ").append(renderer.cyan("/ask <text>")).append("         Send via server agent with streaming\n");
            body.append("  ").append(renderer.cyan("/agent-chat <text>")).append("  Agentic tool loop (local tools)\n");
            body.append("  ").append(renderer.cyan("/btw <question>")).append("     Side question answered outside the conversation\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Local Tools & Agents"))).append("\n");
            body.append("  ").append(renderer.cyan("/local-tools")).append("        List all local CLI tools\n");
            body.append("  ").append(renderer.cyan("/local-tool")).append(" name    Invoke a local tool directly\n");
            body.append("  ").append(renderer.cyan("/local-agents")).append("       List local agent types\n");
            body.append("  ").append(renderer.cyan("/local-agent")).append(" name   Switch local agent type\n");
            body.append("  ").append(renderer.cyan("/model")).append(" [name]       Choose model and thinking/effort (/auth switches vendors)\n");
            body.append("  ").append(renderer.cyan("/model ladder")).append("     Failover wizard (alias: /model failover; status is explicit)\n");
            body.append("  ").append(renderer.cyan("/thinking")).append(" [value|default|status]  Configure supported reasoning effort\n");
            body.append("  ").append(renderer.cyan("/permissions")).append("        View or set tool permissions\n");
            body.append("  ").append(renderer.cyan("/todos")).append("              Show the session task list\n");
            body.append("  ").append(renderer.cyan("/progress-reports")).append(" [n]  Show the last n agent progress reports (default 1)\n");
            body.append("  ").append(renderer.cyan("/progress-reports-subagents")).append(" [n]  Show only subagent progress reports\n");
            body.append("  ").append(renderer.cyan("/plan")).append(" [on|off]       Toggle planning mode (plan → approve → execute)\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Memory & Recall"))).append("\n");
            body.append("  ").append(renderer.cyan("/memory")).append("             Show memory status / toggle\n");
            body.append("  ").append(renderer.cyan("/recall <query>")).append("     Search conversations and RAG\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Session & History"))).append("\n");
            body.append("  ").append(renderer.cyan("/history")).append("            Server-side conversation history\n");
            body.append("  ").append(renderer.cyan("/transcript")).append("         Local transcript file\n");
            body.append("  ").append(renderer.cyan("/diffs [count]")).append("     Recent session diffs, newest first (default 20; 1–100)\n");
            body.append("  ").append(renderer.cyan("/test-milestones")).append("   Session test milestones: auto capture + agent records\n");
            body.append("  ").append(renderer.cyan("/eval [cmd]")).append("        Evaluation suites & run reports (list/report/show/inspect/create/compare/trend)\n");
            body.append("  ").append(renderer.cyan("/perf [cmd]")).append("        Performance harness leaderboard & recommendations (report/recommend/config/stats)\n");
            body.append("  ").append(renderer.cyan("/gateway [cmd]")).append("     Tool Gateway & command guardrails (status/rules/reload/setup; alias: /guardrails)\n");
            body.append("  ").append(renderer.cyan("/copy")).append("              Copy latest assistant response\n");
            body.append("  ").append(renderer.cyan("/conversations")).append("      List all saved conversations\n");
            body.append("  ").append(renderer.cyan("/clear")).append("              Start a new conversation in this process\n");
            body.append("  ").append(renderer.cyan("/reset")).append("              Restart this session in a new process\n");
            body.append("  ").append(renderer.cyan("/reset-all")).append("          Restart every active CLI chat session\n");
            body.append("  ").append(renderer.cyan("/restart")).append("            Alias for /reset\n");
            body.append("  ").append(renderer.cyan("/compact [focus]")).append("    LLM-summarize conversation (local mode only)\n");
            body.append("  ").append(renderer.cyan("/auto-compact ...")).append("   Auto-compaction status and policy\n");
            body.append("  ").append(renderer.cyan("/config")).append("             Show/update session config\n");
            body.append("  ").append(renderer.cyan("/setup")).append("              Reconfigure LLM provider\n");
            body.append("  ").append(renderer.cyan("/onboard")).append("            Guided onboarding wizard (harnesses, subagents, imports, peers)\n");
            body.append("  ").append(renderer.cyan("/explain [section]")).append("  Overview of everything installed and configured\n");
            body.append("  ").append(renderer.cyan("/sources [cmd]")).append("      Manage unified harness sources (peers, blob stores, local dirs, harnesses)\n");
            body.append("  ").append(renderer.cyan("/migrate [args]")).append("     Migrate memories, transcripts & components between peers (wizard when bare)\n");
            body.append("  ").append(renderer.cyan("/title [text]")).append("       Show or change the session title\n");
            body.append("  ").append(renderer.cyan("/dashboard [cmd|topic]")).append("   Session summary + report discovery; refresh/show/hide/status\n");
            body.append("  ").append(renderer.cyan("/dashboard <topic>")).append("   summary/tools/judge/tests/disk/messages/crawl/graph/tokens/tasks/processes\n");
            body.append("  ").append(renderer.cyan("/timeline [filters]")).append("  Session activity timeline (alias: /dashboard-timeline)\n");
            body.append("  ").append(renderer.cyan("/timeline next|inspect:ID|follow|stop")).append("  Page, inspect, or follow retained events\n");
            body.append("  ").append(renderer.cyan("/dashboard-timeline tokens [from:|to:|last N days]")).append("  Project token usage over time, per model (default last 7 days)\n");
            body.append("  ").append(renderer.cyan("/reminder [text]")).append("    List/add/clear; 'interval <n|off>' sets cadence\n");
            body.append("  ").append(renderer.cyan("/reminder-global [text]")).append("Project reminders; optional interval override\n");
            body.append("  ").append(renderer.cyan("/policy-enforce [item]")).append(" Wizard: policy items, trigger, auditor model; interrupt on drift\n");
            body.append("  ").append(renderer.cyan("/policy-enforce-global")).append(" Project policy items, trigger and auditor\n");
            body.append("  ").append(renderer.cyan("/continue [on|off]")).append("  Auto-reply to agent questions; /continue help for options\n");
            body.append("  ").append(renderer.cyan("/continue-trigger")).append("  Manage the /continue trigger keywords; same config\n");
            body.append("  ").append(renderer.cyan("/hooks [help]")).append("  Manage project/global tool hooks; list, add, edit, enable, disable, delete\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Modes"))).append("\n");
            body.append("  ").append(renderer.cyan("/passthrough [agent]")).append("  Launch external CLI agent\n");
            body.append("  ").append(renderer.cyan("/resume")).append("               Browse & resume conversations\n");
            body.append("  ").append(renderer.cyan("/resume-all [options]")).append(" Restore recent exited/crashed conversations\n");
            body.append("  ").append(renderer.cyan("/mode <mode>")).append("          Switch mode (standard/passthrough/plan)\n");
            body.append("  ").append(renderer.cyan("/judge")).append(" [cmd]           Judge control, policy, direction, and global switch\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("RAG & Server Agents"))).append("\n");
            body.append("  ").append(renderer.cyan("/rag")).append(" on|off         Toggle RAG retrieval\n");
            body.append("  ").append(renderer.cyan("/agents")).append("             List server agents\n");
            body.append("  ").append(renderer.cyan("/agent")).append(" <name>       Switch server agent\n");
            body.append("  ").append(renderer.cyan("/tools")).append("              List MCP tools\n");
            body.append("  ").append(renderer.cyan("/tool")).append(" <name> [json] Invoke MCP tool\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Skills"))).append("\n");
            body.append("  ").append(renderer.cyan("/skills")).append("             List all available skills\n");
            body.append("  ").append(renderer.cyan("/<skill> [args]")).append("     Run a skill (e.g. /commit, /review, /fix)\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Roles"))).append("\n");
            body.append("  ").append(renderer.cyan("/roles")).append("              Open role management wizard\n");
            body.append("  ").append(renderer.cyan("/role")).append("               Show current active role\n");
            body.append("  ").append(renderer.cyan("/role <name>")).append("        Assign a role to the current agent\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Workflow"))).append("\n");
            body.append("  ").append(renderer.cyan("/workflow")).append("            Show the active team, its gates, and participant models\n");
            body.append("  ").append(renderer.cyan("/workflow approve [gate]")).append(" Approve the next gate, or a named one\n");
            body.append("  ").append(renderer.cyan("/workflow models [name]")).append(" Review a team's participant models\n");
            body.append("  ").append(renderer.cyan("/workflow model <p>")).append("  Change one participant's model\n");
            body.append("  ").append(renderer.cyan("/workflow create")).append("     Create a team from a template or step by step\n");
            body.append("  ").append(renderer.cyan("/workflow list")).append("      List saved teams with their models\n");
            body.append("  ").append(renderer.cyan("/workflow delete <name>")).append(" Remove a saved workflow\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("General"))).append("\n");
            body.append("  ").append(renderer.cyan("/status")).append("             Connection and session info\n");
            body.append("  ").append(renderer.cyan("/subagent-config")).append("     Subagent concurrency, model-ban and failover settings wizard\n");
            body.append("  ").append(renderer.cyan("/subagent-breakdown")).append("  Where a subagent's tokens came from (startup, skills, tool loads, results)\n");
            body.append("  ").append(renderer.cyan("/ui")).append("                 Display wizard: layout, sidebar and inline content\n");
            body.append("  ").append(renderer.cyan("/redraw")).append("             Repaint the TUI without clearing the conversation\n");
            body.append("  ").append(renderer.cyan("/help")).append("               This help message\n");
            body.append("  ").append(renderer.cyan("/quit")).append("               Exit the chat");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Message Queue"))).append("\n");
            body.append("  ").append(renderer.cyan("/queue <text>")).append("       Add a message to the queue\n");
            body.append("  ").append(renderer.cyan("/queues")).append("               List queued messages\n");
            body.append("  ").append(renderer.cyan("/queue-send")).append("           Send the next queued message\n");
            body.append("  ").append(renderer.cyan("/queue-send <id>")).append("      Send a specific queued message\n");
            body.append("  ").append(renderer.cyan("/queue-send-all")).append("       Send all queued messages\n");
            body.append("  ").append(renderer.cyan("/queue-remove <id>")).append("    Remove a message from the queue\n");
            body.append("  ").append(renderer.cyan("/queue-edit <id> <text>")).append("Edit a queued message\n");
            body.append("  ").append(renderer.cyan("/queue-move <id> <n>")).append("   Reorder a queued message\n");
            body.append("  ").append(renderer.cyan("/queue-clear")).append("          Clear all queued messages\n");
            body.append("  ").append(renderer.cyan("/queue-status")).append("         Show queue status\n");
            body.append("  ").append(renderer.cyan("/loop add <time> <text>")).append("Schedule a session recurring task\n");
            body.append("  ").append(renderer.cyan("/loop-global add <time> <text>")).append("Schedule a project-global task\n");
            body.append("  ").append(renderer.cyan("/loop[-global] list|clear")).append(" List/clear/pause/resume/run/remove schedules\n");
            body.append("  ").append(renderer.cyan("/message-broadcast <text>")).append("   Queue a message for every other active agent\n");
            body.append("  ").append(renderer.cyan("/loop-broadcast add <time> <text>")).append("Recurring broadcast to all active agents\n");
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Hotkeys & Background"))).append("\n");
            body.append("  ").append(renderer.cyan("Escape")).append("              Cancel main LLM/tool operation (not subagents)\n");
            body.append("  ").append(renderer.cyan("Ctrl+B")).append("              Background active subagent invocation\n");
            body.append("  ").append(renderer.cyan("Ctrl+X P")).append("            Toggle planning mode\n");
            body.append("  ").append(renderer.cyan("Ctrl+X T")).append("            Show session task list (todos)\n");
            body.append("  ").append(renderer.cyan("Ctrl+X A")).append("            Cycle agent (coder/planner)\n");
            body.append("  ").append(renderer.cyan("/jobs")).append("               List background tasks\n");
            body.append("  ").append(renderer.cyan("/jobs-remove <id>")).append("   Remove a completed task\n");
            body.append("  ").append(renderer.cyan("/jobs-clear")).append("         Clear all completed tasks\n");
            body.append("  ").append(renderer.cyan("/activity agents")).append("     Open live project-agent activity\n");
            body.append("  ").append(renderer.cyan("/resource-monitor")).append("     Live per-chat CPU/RSS/GPU and managed subprocess controls\n");
            body.append("  ").append(renderer.cyan("/resources help")).append("     Configure resource rules and preview admission classes\n");
            body.append("  ").append(renderer.cyan("/processes")).append("          Show processes, monitors & subagents panel\n");
            body.append("  ").append(renderer.cyan("/process-kill <id>")).append("  Kill a running process\n");
            body.append("  ").append(renderer.cyan("/process-status <id>")).append("Show process or watcher status\n");
            body.append("  ").append(renderer.cyan("/process-monitors")).append("   List process completion monitors\n");
            body.append("  ").append(renderer.cyan("/process-config")).append("     Process timeouts & limits (session, or global)\n");

            body.append("  ").append(renderer.cyan("/statusbar")).append("          Toggle status bar on/off\n");
            body.append("  ").append(renderer.cyan("/auto-dequeue")).append("       Toggle auto-send queued messages\n");
        }

        if (repl.isForceAgentic()) {
            body.append("\\n").append(renderer.bold(renderer.cyan("Crawl controls"))).append("\\n");
            body.append("  ").append(renderer.cyan("/crawl status")).append("       Show run state and budgets\\n");
            body.append("  ").append(renderer.cyan("/crawl pause|resume")).append(" Pause/resume at safe points\\n");
            body.append("  ").append(renderer.cyan("/crawl step")).append("         Permit one agent step\\n");
            body.append("  ").append(renderer.cyan("/crawl approve")).append("      Approve one mutation\\n");
            body.append("  ").append(renderer.cyan("/crawl stop")).append("         Stop the run\\n");
        }
        System.out.println(ascii.panel("Help", body.toString(), AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();
        System.out.println(renderer.dim("  Conversations saved to ~/.kompile/conversations/"));
        System.out.println(renderer.dim("  Resume one: kompile chat --resume <session-id>"));
        System.out.println(renderer.dim("  Restore recent: /resume-all --dry-run, then /resume-all"));
        System.out.println(renderer.dim("  Continue last: kompile chat --continue"));
    }

    private void handleTitle(String requestedTitle) {
        if (requestedTitle == null || requestedTitle.isBlank()) {
            System.out.println(renderer.dim("  Session title: ") + repl.displayedSessionTitle());
            return;
        }
        String updated = repl.setSessionTitle(requestedTitle);
        System.out.println(renderer.green("  Session title updated: ") + updated);
    }

    // ========================================================================
    // Setup / config
    // ========================================================================

    private void runSetup() {
        ChatConfig newConfig = SetupWizard.run();
        if (newConfig == null) {
            System.out.println("Setup cancelled.");
            return;
        }
        if (repl.updateChatConfig(newConfig)) {
            System.out.println(renderer.green(
                    "Provider updated in this session. Existing transcript and conversation context were retained."));
            System.out.println(renderer.dim(
                    "  New messages will use " + newConfig.getProvider() + "/" + newConfig.getModel() + "."));
        } else {
            System.out.println(renderer.dim(
                    "Configuration saved for the next session; this runtime change cannot be applied in-place."));
        }
    }

    // ========================================================================
    // Judge policy configuration (legacy implementation names retained internally)
    // ========================================================================

    private void handleEnforcerCommand(String args) {
        Path wd = repl.getWorkingDirectory();
        String subCmd = args.isBlank() ? "status" : args.split("\\s+")[0].toLowerCase();

        switch (subCmd) {
            case "init", "setup" -> {
                String knownAgent = chatAgent() != null ? chatAgent().getName() : null;
                EnforcerConfig config = repl.runEnforcerSetupWizard(wd, knownAgent);
                if (config != null) {
                    repl.reloadJudgeConfiguration();
                    System.out.println(renderer.green("Judge policy configured and reloaded."));
                } else {
                    System.out.println("Judge policy setup cancelled.");
                }
            }
            case "show", "status" -> {
                // Show live status first
                if (agenticLoop.isInlineEnforcerEnabled()) {
                    System.out.println(renderer.green("  [ACTIVE] " + agenticLoop.describeInlineEnforcer()));
                } else if (agenticLoop.describeInlineEnforcer() != null) {
                    System.out.println(renderer.yellow("  [DISABLED] " + agenticLoop.describeInlineEnforcer() + " — /judge on to enable"));
                } else {
                    System.out.println(renderer.dim("  [OFF] No inline enforcer loaded"));
                }
                EnforcerConfig config = EnforcerConfig.load(wd);
                if (config == null) {
                    System.out.println(renderer.dim("  No judge policy config for this project."));
                    System.out.println(renderer.dim("  Run /judge init to configure."));
                    return;
                }
                System.out.println();
                System.out.println(renderer.bold("  Judge Policy Config"));
                System.out.println("  ──────────────────────────");
                System.out.println("  Agent:         " + renderer.cyan(config.getAgent()));
                System.out.println("  Mode:          " + (config.isKeywordMode() ? "keyword (no LLM)" : "LLM judge"));
                System.out.println("  Max retries:   " + config.getMaxCorrections());
                System.out.println("  Diff archive:  " + (config.isArchiveDiffs() ? "enabled" : "disabled"));
                System.out.println("  Auto-rollback: " + (config.isAutoRollbackOnViolation() ? "yes" : "no"));
                if (config.getRuleFile() != null) {
                    System.out.println("  Rule file:     " + config.getRuleFile());
                }
                if (config.getInlineRules() != null && !config.getInlineRules().isBlank()) {
                    int lines = config.getInlineRules().split("\n").length;
                    System.out.println("  Inline rules:  " + lines + " lines");
                }
                if (!config.getBannedTools().isEmpty()) {
                    System.out.println("  Banned tools:  " + String.join(", ", config.getBannedTools()));
                }
                if (!config.getBannedCommands().isEmpty()) {
                    System.out.println("  Banned cmds:   " + String.join(", ", config.getBannedCommands()));
                }
                if (!config.getBannedKeywords().isEmpty()) {
                    System.out.println("  Banned words:  " + String.join(", ", config.getBannedKeywords()));
                }
                if (!config.getDiffPatternRules().isEmpty()) {
                    System.out.println("  Diff patterns: " + config.getDiffPatternRules().size() + " rules");
                }
                if (config.getDiffPatternsFile() != null) {
                    System.out.println("  Patterns file: " + config.getDiffPatternsFile());
                }
                if (config.getJudgeProvider() != null) {
                    System.out.println("  Judge:         " + config.getJudgeProvider()
                            + (config.getJudgeModel() != null ? "/" + config.getJudgeModel() : ""));
                }
                System.out.println("  Config path:   " + EnforcerConfig.resolveConfigPath(wd));
                System.out.println();
                System.out.println(renderer.dim("  /judge init   — reconfigure"));
                System.out.println(renderer.dim("  /judge delete — remove config"));
                System.out.println(renderer.dim("  /judge run    — show standalone compatibility command"));
                System.out.println();
            }
            case "delete", "remove" -> {
                try {
                    if (EnforcerConfig.delete(wd)) {
                    repl.clearJudgePolicy();
                    System.out.println(renderer.green("Judge policy config deleted and unloaded."));
                    } else {
                        System.out.println(renderer.dim("No enforcer config found."));
                    }
                } catch (Exception e) {
                    System.out.println(renderer.red("Failed: " + e.getMessage()));
                }
            }
            case "run", "start", "launch" -> {
                EnforcerConfig config = EnforcerConfig.load(wd);
                if (config == null) {
                    System.out.println(renderer.dim("No judge policy config. Run /judge init first."));
                    return;
                }
                System.out.println(renderer.dim("Launching enforcer mode..."));
                System.out.println(renderer.dim("Use 'kompile enforcer' for the full interactive session."));
                System.out.println();
                // Build the command line for the user
                StringBuilder cmd = new StringBuilder("kompile enforcer");
                if (config.isKeywordMode()) cmd.append(" --keyword-mode");
                if (!config.isArchiveDiffs()) cmd.append(" --archive-diffs=false");
                if (config.getMaxCorrections() != 2) cmd.append(" --max-corrections=").append(config.getMaxCorrections());
                if (config.getRuleFile() != null) cmd.append(" --rule-file=").append(config.getRuleFile());
                if (config.getDiffPatternsFile() != null) cmd.append(" --diff-patterns=").append(config.getDiffPatternsFile());
                if (!"claude".equals(config.getAgent())) cmd.append(" --agent=").append(config.getAgent());
                System.out.println("  " + renderer.cyan(cmd.toString()));
                System.out.println();
                System.out.println(renderer.dim("  Or just run 'kompile enforcer' — it auto-loads the project config."));
            }
            case "rules" -> {
                EnforcerConfig config = EnforcerConfig.load(wd);
                if (config == null) {
                    System.out.println(renderer.dim("No judge policy config. Run /judge init first."));
                    return;
                }
                try {
                    String rules = config.buildRulesText(wd);
                    if (rules.isBlank()) {
                        System.out.println(renderer.dim("No rules configured."));
                    } else {
                        System.out.println();
                        System.out.println(renderer.bold("  Active Enforcer Rules"));
                        System.out.println("  ──────────────────────────");
                        for (String line : rules.split("\n")) {
                            System.out.println("  " + line);
                        }
                        System.out.println();
                    }
                } catch (Exception e) {
                    System.out.println(renderer.red("Error loading rules: " + e.getMessage()));
                }
            }
            case "on", "enable" -> {
                if (agenticLoop.describeInlineEnforcer() != null) {
                    agenticLoop.setInlineEnforcerEnabled(true);
                    System.out.println(renderer.green("  Enforcer enabled: " + agenticLoop.describeInlineEnforcer()));
                } else {
                    // Try to load from config
                    repl.loadInlineEnforcer(wd);
                    if (agenticLoop.isInlineEnforcerEnabled()) {
                        System.out.println(renderer.green("  Enforcer loaded and enabled: " + agenticLoop.describeInlineEnforcer()));
                    } else {
                        System.out.println(renderer.dim("No judge policy config for this project. Run /judge init first."));
                    }
                }
            }
            case "off", "disable" -> {
                agenticLoop.setInlineEnforcerEnabled(false);
                System.out.println(renderer.yellow("  Enforcer disabled."));
            }
            case "reload" -> {
                repl.reloadJudgeConfiguration();
                if (agenticLoop.isInlineEnforcerEnabled()) {
                    System.out.println(renderer.green("  Judge policy reloaded: " + agenticLoop.describeInlineEnforcer()));
                } else {
                    System.out.println(renderer.dim("No active project judge policy found."));
                }
            }
            default -> {
                System.out.println("Usage: /judge [on|off|init|config|rules|reload|delete]");
                System.out.println();
                System.out.println(renderer.dim("  on      — enable inline enforcer for this session"));
                System.out.println(renderer.dim("  off     — disable inline enforcer"));
                System.out.println(renderer.dim("  reload  — reload config from disk"));
                System.out.println(renderer.dim("  init    — interactive setup wizard"));
                System.out.println(renderer.dim("  show    — view current config (default)"));
                System.out.println(renderer.dim("  rules   — show resolved enforcer rules"));
                System.out.println(renderer.dim("  run     — show launch command"));
                System.out.println(renderer.dim("  delete  — remove project config"));
            }
        }
    }

    // ========================================================================
    // Judge control (/judge) — chat with the judge, give feedback, override
    // ========================================================================

    private void handleJudgeCommand(String args) {
        JudgeCommand command = parseJudgeCommand(args);
        String subCmd = command.subcommand();
        String rest = command.arguments();
        // Deterministic host mandate: needs no judge backend.
        if ("memory".equals(subCmd)) {
            handleMemoryMandateCommand(rest);
            return;
        }
        if ("failed-edit".equals(subCmd) || "failed_edit".equals(subCmd)) {
            handleFailedEditMandateCommand(rest);
            return;
        }
        if ("cost".equals(subCmd)) {
            System.out.print(UsageCostCommand.judgeChatReport(rest, repl.getWorkingDirectory(), sessionId));
            return;
        }
        ai.kompile.cli.main.chat.enforcer.JudgeControl control = repl.getJudgeControl();
        if (control == null) {
            System.out.println(renderer.red("Judge control is not available in this session."));
            return;
        }

        if (args == null || args.isBlank()) {
            if (openInteractiveJudgeMenu(control)) {
                return;
            }
            printJudgeStatus(control);
            return;
        }

        switch (subCmd) {
            case "status", "show" -> printJudgeStatus(control);
            case "on", "enable", "resume" -> {
                if (repl.setJudgeSessionEnabled(true)) {
                    System.out.println(renderer.green("  Judge enabled for this session."));
                } else {
                    System.out.println(renderer.yellow(
                            "  Judge is globally disabled. Use /judge global on first."));
                }
            }
            case "off", "disable", "pause" -> {
                repl.setJudgeSessionEnabled(false);
                System.out.println(renderer.yellow(
                        "  Judge intervention disabled for this session; chat remains available."));
            }
            case "global" -> handleJudgeGlobal(rest);
            case "workflow" -> handleWorkflowCommand(rest);
            case "direction" -> handleDirectionCommand(rest);
            case "policy" -> handleEnforcerCommand(rest);
            case "init", "setup", "config", "rules", "reload", "delete", "remove",
                 "run", "start", "launch" -> handleEnforcerCommand(
                    "config".equals(subCmd) ? "show" : subCmd + (rest.isBlank() ? "" : " " + rest));
            case "chat", "talk" -> handleJudgeChat(rest);
            case "feedback", "guidance" -> handleJudgeFeedback(control, rest);
            case "approve" -> {
                if (rest.isBlank()) {
                    System.out.println("Usage: /judge approve [--pattern] <bash command> | off");
                    return;
                }
                boolean cancel = "off".equalsIgnoreCase(rest) || "cancel".equalsIgnoreCase(rest);
                boolean pattern = rest.equals("--pattern") || rest.startsWith("--pattern ");
                try {
                    if (pattern) control.approvePatternNext(rest.substring("--pattern".length()).trim());
                    else control.approveCommandNext(cancel ? "" : rest);
                } catch (IllegalArgumentException invalid) {
                    System.out.println(renderer.red("  Invalid approval pattern: " + invalid.getMessage()));
                    return;
                }
                System.out.println(renderer.yellow(cancel ? "  Command approval cancelled."
                        : "  Approved " + (pattern ? "bash token pattern" : "exact bash command")
                        + " for the next turn only: " + control.getApprovedCommandNext()));
                if (pattern) System.out.println(renderer.dim(
                        "  * matches within one argument (not /); final ** accepts remaining arguments. No shell operators or expansion."));
                System.out.println(renderer.dim("  Permissions, workflow and dedicated-tool/managed-memory protections remain active."));
                System.out.println(renderer.dim("  This does not execute a command. Ask the agent to retry in your next turn."));
            }
            case "override", "bypass", "allow-next" -> {
                boolean enable = !"off".equalsIgnoreCase(rest) && !"cancel".equalsIgnoreCase(rest);
                control.setOverrideNext(enable);
                if (enable) {
                    System.out.println(renderer.yellow("  Judge override ARMED for the next turn:"));
                    System.out.println(renderer.dim("  · turn review still evaluates and logs, but is report-only"));
                    System.out.println(renderer.dim("  · explicit hard MCP policy remains active for this one-shot override"));
                    System.out.println(renderer.dim("  · use /judge off to disable every judge lane for the session"));
                    System.out.println(renderer.dim("  · cancel before it fires with: /judge override off"));
                } else {
                    System.out.println(renderer.green("  Judge override disarmed — normal turn enforcement resumes."));
                }
            }
            case "judgements", "history" -> printJudgeJudgements(rest);
            case "restart" -> {
                String message = repl.restartJudge();
                System.out.println(renderer.green(message));
            }
            case "agent" -> {
                if (rest.isBlank()) {
                    System.out.println("Usage: /judge agent <name>  (e.g. claude, codex, gemini)");
                    return;
                }
                System.out.println(renderer.green(repl.modifyJudge(rest)));
            }
            case "help", "usage" -> printJudgeUsage();
            default -> throw new IllegalStateException("Unhandled /judge command: " + subCmd);
        }
    }

    private boolean openInteractiveJudgeMenu(JudgeControl control) {
        Path wd = repl.getWorkingDirectory();
        String knownAgent = chatAgent() != null ? chatAgent().getName() : null;
        return repl.openEnforcerMenu(new EnforcerMenuWizard.Actions() {
            @Override
            public EnforcerMenuWizard.Status currentStatus() {
                String policy = agenticLoop.describeInlineEnforcer();
                boolean policyActive = repl.isJudgeGloballyEnabled() && repl.isJudgeSessionEnabled()
                        && agenticLoop.isInlineEnforcerEnabled();
                String policySummary = policy == null ? "not configured"
                        : (policyActive ? policy : policy + " (off)");
                DirectionJudge direction = repl.getDirectionJudge();
                String directionState = direction == null ? "not configured"
                        : (direction.isEnabled() ? "enabled" : "off");
                WorkflowController.Status wf = agenticLoop.workflowStatus();
                String workflowMode = wf.effectiveMode() == WorkflowPolicy.Mode.OFF ? "off"
                        : wf.effectiveMode() == WorkflowPolicy.Mode.ENFORCED ? "enforced" : "advisory";
                boolean memoryOn = MemoryResponseMandate.Settings.load(wd).enabled();
                return new EnforcerMenuWizard.Status(
                        repl.isJudgeGloballyEnabled(),
                        repl.isJudgeSessionEnabled(),
                        repl.describeJudge(),
                        policySummary,
                        EnforcerConfig.exists(wd),
                        memoryOn,
                        workflowMode,
                        directionState);
            }

            @Override
            public String runSetupWizard(LineReader reader) {
                EnforcerConfig config = EnforcerSetupWizard.runWithReader(reader, wd, knownAgent);
                if (config != null) {
                    repl.reloadJudgeConfiguration();
                    return "Enforcer & Judge policy saved and reloaded.";
                }
                return "Setup wizard cancelled.";
            }

            @Override
            public String toggleSession() {
                boolean next = !repl.isJudgeSessionEnabled();
                if (next && !repl.setJudgeSessionEnabled(true)) {
                    return "Judge is globally disabled — toggle global switch (3) first.";
                }
                if (!next) {
                    repl.setJudgeSessionEnabled(false);
                }
                return next ? "Judge enabled for this session." : "Judge disabled for this session.";
            }

            @Override
            public String toggleGlobal() {
                boolean next = !repl.isJudgeGloballyEnabled();
                handleJudgeGlobal(next ? "on" : "off");
                return next ? "Global judge enabled." : "Global judge disabled.";
            }

            @Override
            public String toggleMemoryMandate() {
                boolean next = !MemoryResponseMandate.Settings.load(wd).enabled();
                handleMemoryMandateCommand(next ? "on" : "off");
                return next ? "Memory-before-response mandate ON." : "Memory-before-response mandate OFF.";
            }

            @Override
            public void showRules() {
                handleEnforcerCommand("rules");
            }

            @Override
            public void showJudgements() {
                printJudgeJudgements("");
            }

            @Override
            public String reloadConfig() {
                repl.reloadJudgeConfiguration();
                return "Reloaded enforcer & judge config from disk.";
            }
        });
    }

    private void printJudgeStatus(ai.kompile.cli.main.chat.enforcer.JudgeControl control) {
        System.out.println();
        System.out.println(renderer.bold("  Judge Control"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println("  Global:     " + (repl.isJudgeGloballyEnabled()
                ? renderer.green("enabled") : renderer.yellow("disabled")));
        System.out.println("  Session:    " + (repl.isJudgeSessionEnabled()
                ? renderer.green("enabled") : renderer.yellow("disabled")));
        System.out.println("  Backend:    " + renderer.cyan(repl.describeJudge()));
        System.out.println("  Auth:       " + renderer.dim(repl.describeJudgeAuth()));
        System.out.println("  Deadline:   " + renderer.dim(repl.describeJudgeDeadline()));
        System.out.println("  Health:     " + renderer.dim(repl.describeJudgeHealth()));
        System.out.println("  Cost:       " + renderer.cyan(repl.judgeSessionCostSummary()));
        System.out.println("  Chat:       " + (repl.isJudgeChatAvailable()
                ? renderer.green("available independently of intervention")
                : renderer.yellow("no backend available")));
        String policy = agenticLoop.describeInlineEnforcer();
        boolean policyActive = repl.isJudgeGloballyEnabled() && repl.isJudgeSessionEnabled()
                && agenticLoop.isInlineEnforcerEnabled();
        System.out.println("  Policy:     " + (policy == null
                ? renderer.dim("not configured")
                : (policyActive ? renderer.green(policy) : renderer.yellow(policy + " (off)"))));
        ai.kompile.cli.main.chat.enforcer.DirectionJudge direction = repl.getDirectionJudge();
        System.out.println("  Direction:  " + (direction == null
                ? renderer.dim("not configured")
                : (direction.isEnabled() ? renderer.green("enabled") : renderer.yellow("off"))));
        WorkflowController.Status workflow = agenticLoop.workflowStatus();
        System.out.println("  Workflow:   " + (workflow.effectiveMode() == WorkflowPolicy.Mode.OFF
                ? renderer.dim("off")
                : workflow.effectiveMode() == WorkflowPolicy.Mode.ENFORCED
                        ? renderer.green("enforced") : renderer.yellow("advisory")));
        if (control.hasGuidance()) {
            System.out.println("  Guidance:   " + renderer.green("active"));
            for (String line : control.getGuidance().split("\n", 20)) {
                System.out.println(renderer.dim("    " + line));
            }
        } else {
            System.out.println("  Guidance:   " + renderer.dim("(none — /judge feedback <text> to correct the judge)"));
        }
        System.out.println("  Override:   " + (control.isOverrideNextSet()
                ? renderer.yellow("ARMED for next turn (turn review report-only; hard MCP policy active)")
                : renderer.dim("not armed")));
        System.out.println("  Approved command (next turn): " + (control.getApprovedCommandNext().isBlank()
                ? renderer.dim("none") : renderer.yellow((control.isApprovalPatternNext() ? "pattern: " : "exact: ")
                        + control.getApprovedCommandNext())));
        System.out.println("  State file: " + renderer.dim(control.getFile().toString()));
        System.out.println();
        System.out.println(renderer.dim("  /judge chat [msg]        talk with the judge (no msg = interactive)"));
        System.out.println(renderer.dim("  /judge on|off            enable/disable every judge lane this session"));
        System.out.println(renderer.dim("  /judge global on|off     persistent master switch for every session"));
        System.out.println(renderer.dim("  /judge init|rules|reload configure the project judge policy"));
        System.out.println(renderer.dim("  /judge workflow ...      configure deterministic workflow gates"));
        System.out.println(renderer.dim("  /judge memory on|off     memory call before every response (on by default)"));
        System.out.println(renderer.dim("  /judge direction ...     configure goal-drift monitoring"));
        System.out.println(renderer.dim("  /judge feedback <text>   durable guidance for every future verdict"));
        System.out.println(renderer.dim("  /judge approve [--pattern] <cmd>   approve next turn; off cancels"));
        System.out.println(renderer.dim("  /judge override [off]    one-shot report-only turn; hard MCP policy stays active"));
        System.out.println(renderer.dim("  /judge judgements [n]    show the judge's recent verdicts"));
        System.out.println(renderer.dim("  /judge cost [args]       dedicated judge token & cost breakdown (default: this session)"));
        System.out.println(renderer.dim("  /judge restart|agent X   restart judge with fresh credentials / switch judge agent"));
        System.out.println();
    }

    private void handleJudgeGlobal(String args) {
        HarnessConfig config = HarnessConfig.load(objectMapper);
        String value = args == null ? "" : args.trim().toLowerCase(Locale.ROOT);
        if (value.isBlank() || "status".equals(value) || "show".equals(value)) {
            System.out.println("  Judge global setting: " + (config.isJudgeGlobalEnabled()
                    ? renderer.green("enabled") : renderer.yellow("disabled")));
            System.out.println("  Config: " + renderer.dim(HarnessConfig.getConfigFilePath().toString()));
            return;
        }
        if (!"on".equals(value) && !"enable".equals(value)
                && !"off".equals(value) && !"disable".equals(value)) {
            System.out.println("Usage: /judge global [on|off|status]");
            return;
        }
        boolean enabled = "on".equals(value) || "enable".equals(value);
        config.setJudgeGlobalEnabled(enabled);
        config.save(objectMapper);
        repl.setJudgeGloballyEnabled(enabled);
        System.out.println(enabled
                ? renderer.green("  Judge enabled globally and for this session.")
                : renderer.yellow(
                        "  Judge intervention disabled globally; configured judge chat remains available."));
    }

    // ========================================================================
    // Memory mandate (/enforcer memory) — on by default, opt out per project
    // ========================================================================

    private void handleMemoryMandateCommand(String args) {
        String sub = args == null || args.isBlank() ? "status" : args.trim().toLowerCase(Locale.ROOT);
        Path wd = repl.getWorkingDirectory();
        try {
            switch (sub) {
                case "status", "show" -> { }
                case "on", "enable", "off", "disable" -> {
                    EnforcerConfig config = EnforcerConfig.load(wd);
                    if (config == null) {
                        if (EnforcerConfig.exists(wd)) {
                            System.out.println(renderer.red("  " + EnforcerConfig.resolveConfigPath(wd)
                                    + " could not be read; fix it before changing the memory mandate."));
                            return;
                        }
                        config = new EnforcerConfig();
                    }
                    config.setMemoryBeforeResponse("on".equals(sub) || "enable".equals(sub));
                    config.save(wd);
                }
                default -> {
                    System.out.println("Usage: /enforcer memory [status|on|off]");
                    return;
                }
            }
        } catch (java.io.IOException e) {
            System.out.println(renderer.red("  Could not save the memory mandate setting: " + e.getMessage()));
            return;
        }
        ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate.Settings settings =
                ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate.Settings.load(wd);
        System.out.println(settings.enabled()
                ? renderer.green("  Memory mandate ON: every response must follow a memory call this turn (max "
                        + settings.maxCorrections() + " corrections). /enforcer memory off opts this project out.")
                : renderer.yellow("  Memory mandate OFF for this project. /enforcer memory on re-enables it."));
    }

    private void handleFailedEditMandateCommand(String args) {
        String sub = args == null || args.isBlank() ? "status" : args.trim().toLowerCase(Locale.ROOT);
        Path wd = repl.getWorkingDirectory();
        try {
            switch (sub) {
                case "status", "show" -> { }
                case "on", "enable", "off", "disable" -> {
                    EnforcerConfig config = EnforcerConfig.load(wd);
                    if (config == null) {
                        if (EnforcerConfig.exists(wd)) {
                            System.out.println(renderer.red("  " + EnforcerConfig.resolveConfigPath(wd)
                                    + " could not be read; fix it before changing the failed-edit mandate."));
                            return;
                        }
                        config = new EnforcerConfig();
                    }
                    config.setBlockOnFailedEdit("on".equals(sub) || "enable".equals(sub));
                    config.save(wd);
                }
                default -> {
                    System.out.println("Usage: /enforcer failed-edit [status|on|off]");
                    return;
                }
            }
        } catch (java.io.IOException e) {
            System.out.println(renderer.red("  Could not save the failed-edit mandate setting: " + e.getMessage()));
            return;
        }
        ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Settings settings =
                ai.kompile.cli.main.chat.enforcer.FailedEditMandate.Settings.load(wd);
        System.out.println(settings.enabled()
                ? renderer.green("  Failed-edit mandate ON: any failed edit blocks unrelated operations until every failed edit is applied cleanly. /enforcer failed-edit off opts this project out.")
                : renderer.yellow("  Failed-edit mandate OFF for this project. /enforcer failed-edit on re-enables it."));
    }

    // ========================================================================
    // Workflow profile (/judge workflow)
    // ========================================================================

    private void handleWorkflowCommand(String args) {
        String[] parts = args == null || args.isBlank()
                ? new String[] {"status"} : args.trim().split("\\s+", 2);
        String command = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].trim() : "";
        try {
            switch (command) {
                case "status", "show" -> printWorkflowStatus();
                case "reload", "default", "configured" -> {
                    agenticLoop.reloadWorkflowConfiguration();
                    System.out.println(renderer.green("  Workflow profile reloaded from project config."));
                    printWorkflowStatus();
                }
                case "off", "disable", "disabled",
                     "advisory", "advise", "guided", "guide",
                     "enforced", "enforce", "strict" -> {
                    WorkflowPolicy.Mode mode = WorkflowPolicy.Mode.parse(command);
                    List<String> skills = parseWorkflowSkills(rest);
                    agenticLoop.setWorkflowSessionMode(mode, skills);
                    System.out.println(renderer.green("  Workflow session mode set to "
                            + mode.name().toLowerCase(Locale.ROOT) + "."));
                    printWorkflowStatus();
                }
                case "help", "usage" -> printWorkflowUsage();
                default -> {
                    System.out.println(renderer.red(
                            "Unknown /judge workflow subcommand: " + command));
                    printWorkflowUsage();
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.out.println(renderer.red("  Workflow configuration failed: " + e.getMessage()));
        }
    }

    private void printWorkflowStatus() {
        WorkflowController.Status status = agenticLoop.workflowStatus();
        System.out.println();
        System.out.println(renderer.bold("  Host Workflow Profile"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println("  Configured: " + status.configuredMode().name().toLowerCase(Locale.ROOT));
        System.out.println("  Effective:  " + status.effectiveMode().name().toLowerCase(Locale.ROOT)
                + (status.sessionOverride() ? " (session override)" : ""));
        System.out.println("  Skills:     " + (status.requiredSkills().isEmpty()
                ? renderer.dim("none") : String.join(", ", status.requiredSkills())));
        System.out.println("  Memories:   " + (status.requiredMemories().isEmpty()
                ? renderer.dim("none") : String.join(", ", status.requiredMemories())));
        System.out.println("  Plan gate:  " + (status.requirePlanBeforeMutation()
                ? "todowrite add/set required before mutation" : "disabled"));
        System.out.println("  Corrections: " + status.maxCorrections());
        System.out.println("  Scope:      standard/headless agentic loop");
        if (!status.globalEnabled() || !status.sessionEnabled()) {
            System.out.println(renderer.yellow("  Disabled by the "
                    + (!status.globalEnabled() ? "global" : "session") + " judge switch."));
        }
        System.out.println();
    }

    private static List<String> parseWorkflowSkills(String value) {
        if (value == null || value.isBlank()) return null;
        if ("none".equalsIgnoreCase(value) || "clear".equalsIgnoreCase(value)) {
            return List.of();
        }
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (String item : value.split("[,\\s]+")) {
            if (!item.isBlank()) names.add(item.trim());
        }
        return List.copyOf(names);
    }

    private void printWorkflowUsage() {
        System.out.println();
        System.out.println(renderer.bold("  /judge workflow usage"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println(renderer.dim("  status                         show effective profile"));
        System.out.println(renderer.dim("  enforced [skill,...]           block mutation before plan"));
        System.out.println(renderer.dim("  advisory [skill,...]           inject guidance without blocking"));
        System.out.println(renderer.dim("  off                            disable for this session"));
        System.out.println(renderer.dim("  reload                         clear override and reload config"));
        System.out.println(renderer.dim("  Persist with enforcer_config workflow_* fields."));
        System.out.println();
    }

    // ========================================================================
    // Direction judge (/judge direction; /direction remains a compatibility alias)
    // ========================================================================

    private void handleDirectionCommand(String args) {
        ai.kompile.cli.main.chat.enforcer.DirectionJudge judge = repl.getDirectionJudge();
        String[] parts = args == null || args.isBlank()
                ? new String[] {"status"} : args.trim().split("\\s+", 2);
        String subCmd = parts[0].toLowerCase(java.util.Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].trim() : "";

        if (judge == null) {
            // Off by default — explain exactly how to turn it on.
            if ("help".equals(subCmd) || "usage".equals(subCmd)) {
                printDirectionUsage();
                return;
            }
            System.out.println(renderer.yellow(
                    "  Direction monitoring is OFF in this session."));
            System.out.println(renderer.dim(
                    "  It is strictly opt-in: add \"directionMonitoring\": true to"));
            System.out.println(renderer.dim(
                    "  .kompile/enforcer-config.json (or /judge reload after editing),"));
            System.out.println(renderer.dim(
                    "  or run: kompile enforcer init --direction-monitoring"));
            printDirectionUsage();
            return;
        }

        switch (subCmd) {
            case "status", "show" -> printDirectionStatus(judge);
            case "goal", "set-goal" -> {
                if (rest.isBlank()) {
                    System.out.println("Usage: /judge direction goal <text>   (or '... goal clear' to reset)");
                    return;
                }
                if ("clear".equalsIgnoreCase(rest) || "none".equalsIgnoreCase(rest)) {
                    judge.setGoal(null);
                    System.out.println(renderer.green(
                            "  Direction goal cleared — the judge will use each turn's user message."));
                } else {
                    judge.setGoal(rest);
                    System.out.println(renderer.green("  Direction goal set: " + rest));
                }
                System.out.println(renderer.dim(
                        "  Session-scoped: 'kompile enforcer init --direction-goal \"...\"' persists it."));
            }
            case "on" -> {
                judge.setEnabled(true);
                System.out.println(renderer.green("  Direction judge enabled."));
            }
            case "off" -> {
                judge.setEnabled(false);
                System.out.println(renderer.yellow(
                        "  Direction judge disabled for this session."));
                System.out.println(renderer.dim(
                        "  The project keeps directionMonitoring=true; /judge direction on re-enables it."));
            }
            case "reset", "reset-streak" -> {
                judge.resetCrossTurnState();
                System.out.println(renderer.green(
                        "  Cross-turn direction streak and history reset for this session."));
            }
            case "reload" -> {
                repl.loadDirectionJudge(repl.getWorkingDirectory());
                ai.kompile.cli.main.chat.enforcer.DirectionJudge reloaded = repl.getDirectionJudge();
                if (reloaded != null) {
                    System.out.println(renderer.green("  Direction judge reloaded: "
                            + reloaded.describe()));
                } else {
                    System.out.println(renderer.yellow(
                            "  Direction monitoring stayed OFF — the project config does not"));
                    System.out.println(renderer.dim(
                            "  enable it (\"directionMonitoring\": true), or no judge backend is available."));
                }
            }
            case "help", "usage" -> printDirectionUsage();
            default -> {
                System.out.println(renderer.red("Unknown /judge direction subcommand: " + subCmd));
                printDirectionUsage();
            }
        }
    }

    // ========================================================================
    // Deflection monitor (/deflection) — deterministic ownership-mandate lane
    // ========================================================================

    private void handleDeflectionCommand(String args) {
        var monitor = repl.getDeflectionMonitor();
        String[] parts = args == null || args.isBlank()
                ? new String[] {"status"} : args.trim().split("\\s+", 2);
        String subCmd = parts[0].toLowerCase(java.util.Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].trim() : "";

        if (monitor == null) {
            // Off by default — explain exactly how to turn it on.
            if ("help".equals(subCmd) || "usage".equals(subCmd)) {
                printDeflectionUsage();
                return;
            }
            System.out.println(renderer.yellow(
                    "  Deflection monitoring is OFF in this session."));
            System.out.println(renderer.dim(
                    "  It is strictly opt-in: add \"deflectionDetection\": true to"));
            System.out.println(renderer.dim(
                    "  .kompile/enforcer-config.json (or /judge reload after editing)."));
            printDeflectionUsage();
            return;
        }

        switch (subCmd) {
            case "status", "show" -> printDeflectionStatus(monitor);
            case "reload" -> {
                repl.loadDeflectionMonitor(repl.getWorkingDirectory());
                var reloaded = repl.getDeflectionMonitor();
                if (reloaded != null) {
                    System.out.println(renderer.green("  Deflection monitor reloaded."));
                } else {
                    System.out.println(renderer.yellow(
                            "  Deflection monitoring stayed OFF — the project config does not"));
                    System.out.println(renderer.dim(
                            "  enable it (\"deflectionDetection\": true)."));
                }
            }
            case "help", "usage" -> printDeflectionUsage();
            default -> {
                System.out.println(renderer.red("Unknown /deflection subcommand: " + subCmd));
                printDeflectionUsage();
            }
        }
    }

    private void printDeflectionStatus(
            ai.kompile.cli.main.chat.enforcer.deflection.DeflectionMonitor monitor) {
        var options = monitor.getOptions();
        System.out.println();
        System.out.println(renderer.bold("  Deflection Monitor (ownership mandate)"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println("  Mode:      " + renderer.cyan(options.mode()));
        System.out.println("  Posture:   " + (options.reportOnly()
                ? renderer.yellow("report-only (never corrects)")
                : "enforcing (corrections + cross-turn stop)"));
        System.out.println("  Threshold: " + options.confidenceThreshold());
        System.out.println("  Receipts:  " + (options.requireReceipts()
                ? "required (signal ∧ ¬evidence)"
                : renderer.red("NOT required — phrase-only mode")));
        System.out.println("  Corrections: " + monitor.getCorrectionsThisTurn()
                + "/" + options.maxCorrections() + " used this turn");
        System.out.println("  Streak:    " + monitor.getConsecutiveDeflectingTurns()
                + " consecutive deflecting turn(s)"
                + (options.crossTurnLimit() == 0
                        ? " (cross-turn off)"
                        : " / stop at " + options.crossTurnLimit()));
        System.out.println();
    }

    private void printDeflectionUsage() {
        System.out.println();
        System.out.println(renderer.bold("  /deflection usage"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println(renderer.dim("  status   — mode, posture, threshold, counters (default)"));
        System.out.println(renderer.dim("  reload   — re-read .kompile/enforcer-config.json"));
        System.out.println(renderer.dim("  help     — this usage"));
        System.out.println(renderer.dim("  Enable: \"deflectionDetection\": true in"));
        System.out.println(renderer.dim("  .kompile/enforcer-config.json, then /deflection reload."));
        System.out.println(renderer.dim("  See docs/architecture/enforcer-deflection-design.md."));
        System.out.println();
    }

    private void printDirectionStatus(ai.kompile.cli.main.chat.enforcer.DirectionJudge judge) {
        System.out.println();
        System.out.println(renderer.bold("  Direction Judge (goal-drift monitor)"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println("  Backend:   " + renderer.cyan(judge.describe()));
        System.out.println("  Enabled:   " + (judge.isEnabled()
                ? renderer.green("yes") : renderer.yellow("no (/judge direction on)")));
        System.out.println("  Mode:      " + (judge.isReportOnly()
                ? renderer.yellow("report-only (never redirects or halts)")
                : "active (redirect in place; halt after redirect budget)"));
        System.out.println("  Cadence:   every " + judge.getCheckEvery() + " model iterations");
        System.out.println("  Redirects: " + judge.getMaxRedirects() + " max per turn ("
                + judge.getRedirectsThisTurn() + " used this turn, "
                + judge.getChecksThisTurn() + " checks)");
        System.out.println("  Acts at:   confidence >= " + judge.getConfidenceThreshold());
        ai.kompile.cli.main.chat.enforcer.DirectionJudge.SessionState state =
                judge.getSessionState();
        System.out.println("  Cross-turn: " + state.consecutiveDriftTurns() + " consecutive / "
                + (state.crossTurnDriftLimit() == 0
                        ? "disabled" : state.crossTurnDriftLimit() + " limit")
                + " · " + state.totalDriftTurns() + " drift-affected / "
                + state.assessedTurns() + " assessed turns");
        if (state.lastDriftReason() != null) {
            System.out.println("  Last drift: " + renderer.yellow(state.lastDriftReason()));
        }
        String goal = judge.getGoal();
        if (goal != null) {
            System.out.println("  Goal:      " + renderer.green(goal));
            System.out.println(renderer.dim("             (session goal — /judge direction goal clear to reset)"));
        } else {
            System.out.println("  Goal:      " + renderer.dim("(none — using each turn's user message)"));
        }
        System.out.println();
        System.out.println(renderer.dim("  /judge direction goal <text>  set a session goal (or 'clear')"));
        System.out.println(renderer.dim("  /judge direction on|off       enable/disable direction checks"));
        System.out.println(renderer.dim("  /judge direction reset        clear cross-turn streak/history"));
        System.out.println(renderer.dim("  /judge reload                 re-read the project config"));
        if (judge.getStateFile() != null) {
            System.out.println("  State file: " + renderer.dim(judge.getStateFile().toString()));
        }
        System.out.println(renderer.dim("  /judge direction help"));
        System.out.println();
    }

    private void printDirectionUsage() {
        System.out.println();
        System.out.println(renderer.bold("  /judge direction usage"));
        System.out.println("  ──────────────────────────────────────────");
        System.out.println(renderer.dim("  status                    show judge state, goal, and counters"));
        System.out.println(renderer.dim("  goal <text>               set a session goal (or 'clear')"));
        System.out.println(renderer.dim("  on|off                    enable/disable for this session"));
        System.out.println(renderer.dim("  reset                     clear cross-turn streak/history"));
        System.out.println(renderer.dim("  reload                    re-read the project config"));
        System.out.println();
    }

    private void handleJudgeChat(String message) {
        if (message.isBlank()) {
            System.out.println(renderer.dim(
                    "  Use /judge chat <message> or simply /judge <message>."));
            System.out.println(renderer.dim(
                    "  Repeated messages keep the judge conversation history; intervention can remain off."));
            return;
        }
        String reply = repl.sendToJudge(message);
        System.out.println();
        System.out.println(renderer.bold("  Judge:") + " " + reply.strip());
        System.out.println();
    }

    private void handleJudgeFeedback(ai.kompile.cli.main.chat.enforcer.JudgeControl control,
                                     String text) {
        if (text.isBlank()) {
            if (control.hasGuidance()) {
                System.out.println(renderer.dim("  Current guidance:"));
                for (String line : control.getGuidance().split("\n", 20)) {
                    System.out.println("    " + line);
                }
            } else {
                System.out.println("Usage: /judge feedback <text>   (or '/judge feedback clear' to remove)");
            }
            return;
        }
        if ("clear".equalsIgnoreCase(text) || "none".equalsIgnoreCase(text)
                || "off".equalsIgnoreCase(text)) {
            control.clearGuidance();
            System.out.println(renderer.green("  Judge guidance cleared."));
            return;
        }
        control.setGuidance(text);
        System.out.println(renderer.green("  Judge guidance saved — injected into every future judge prompt:"));
        for (String line : text.split("\n", 20)) {
            System.out.println(renderer.dim("    " + line));
        }
        System.out.println(renderer.dim("  Persists for this session across restarts ("
                + control.getFile().getFileName() + ")."));
    }

    private void printJudgeJudgements(String rest) {
        int limit = 10;
        if (!rest.isBlank()) {
            try {
                limit = Math.max(1, Math.min(100, Integer.parseInt(rest.split("\\s+")[0])));
            } catch (NumberFormatException ignored) {
                // keep default
            }
        }
        java.util.List<ai.kompile.cli.main.chat.enforcer.JudgementRecord> records =
                repl.judgeHistory(limit);
        if (records.isEmpty()) {
            System.out.println(renderer.dim("  No judgements recorded for this session yet."));
            return;
        }
        System.out.println();
        System.out.println(renderer.bold("  Recent Judgements (newest first, last " + limit + ")"));
        System.out.println("  ──────────────────────────────────────────");
        for (int i = records.size() - 1; i >= 0; i--) {
            ai.kompile.cli.main.chat.enforcer.JudgementRecord r = records.get(i);
            // User decisions (CONTROL/OVERRIDE) carry their action in status, not a verdict.
            boolean userDecision = "user".equals(r.getJudgeMode()) && r.getStatus() != null;
            String verdict = userDecision ? r.getStatus()
                    : r.isStop() ? "STOP"
                    : r.isCompliant() ? "ALLOW" : "CORRECT";
            String color = r.isCompliant() && !r.isStop()
                    ? renderer.green(verdict) : renderer.yellow(verdict);
            System.out.println("  [" + (r.getTimestamp() == null ? "?" : r.getTimestamp()) + "] "
                    + r.getPhase() + " · " + color
                    + (r.getBackend() == null || r.getBackend().isBlank() ? "" : " · " + r.getBackend())
                    + (r.getLatencyMs() > 0 ? " · " + r.getLatencyMs() + "ms" : ""));
            String reasoning = r.getReasoning();
            if (reasoning != null && !reasoning.isBlank()) {
                System.out.println(renderer.dim("      " + reasoning));
            }
        }
        System.out.println();
    }

    private void printJudgeUsage() {
        System.out.println("Usage: /judge [message | status|on|off|global|workflow|init|config|rules|direction|chat|ask|feedback|approve|override|judgements|restart|agent]");
        System.out.println();
        System.out.println(renderer.dim("  status              — guidance, override state, backend health"));
        System.out.println(renderer.dim("  on|off              — enable/disable intervention this session; chat stays available"));
        System.out.println(renderer.dim("  global on|off       — persistent intervention switch for every session"));
        System.out.println(renderer.dim("  init|config|rules   — configure or inspect project judge policy"));
        System.out.println(renderer.dim("  workflow ...        — required skills and plan-before-mutation gate"));
        System.out.println(renderer.dim("  memory on|off       — require a memory call before every response (on by default)"));
        System.out.println(renderer.dim("  direction ...       — configure goal-drift checks"));
        System.out.println(renderer.dim("  chat <message>      — converse with the judge using normal REPL turns"));
        System.out.println(renderer.dim("  <message>           — shorthand for chat (for example: /judge why did you block that?)"));
        System.out.println(renderer.dim("  ask <message>       — explicit chat alias; conversation remains available while intervention is off"));
        System.out.println(renderer.dim("  feedback <text>     — durable guidance injected into every verdict"));
        System.out.println(renderer.dim("  feedback clear      — remove durable guidance"));
        System.out.println(renderer.dim("  approve <command>   — override judge for exact bash command next turn; does not execute it"));
        System.out.println(renderer.dim("  approve --pattern <pattern> — token globs, e.g. git log ** or rm -rf target/cache-*"));
        System.out.println(renderer.dim("  * stays within one argument and path component; final ** permits remaining arguments"));
        System.out.println(renderer.dim("  Patterns reject chaining, redirects, substitutions, shell globs and .. paths; use exact approval for complex shell"));
        System.out.println(renderer.dim("  approve off         — cancel pending command approval"));
        System.out.println(renderer.dim("  override            — report-only turn review; hard MCP policy stays active"));
        System.out.println(renderer.dim("  override off        — disarm a pending override"));
        System.out.println(renderer.dim("  judgements [n]      — show recent judge verdicts"));
        System.out.println(renderer.dim("  restart             — restart the judge backend"));
        System.out.println(renderer.dim("  agent <name>        — switch the judge agent (claude, codex, …)"));
        System.out.println();
    }

    private void forwardCommandToAgent(String args) {
        if (args.isBlank()) {
            System.out.println("Usage: /forward <command> [args]");
            System.out.println(renderer.dim("  Forwards a slash command to the underlying agent CLI."));
            return;
        }
        String slashCmd = args.startsWith("/") ? args : "/" + args;
        String agentBinary = AgentCommandForwarder.resolveAgentBinary(repl.getAgentName());
        if (agentBinary == null) {
            agentBinary = HarnessInstaller.ensureInstalled(repl.getAgentName(), System.out::println);
        }
        if (agentBinary == null) {
            System.out.println(renderer.yellow("Agent '" + repl.getAgentName() + "' not found on PATH."
                    + (HarnessInstaller.canInstall(repl.getAgentName())
                    ? " Install it with /install " + repl.getAgentName() + "." : "")));
            System.out.println(renderer.dim("Supported agents: " + String.join(", ",
                    ai.kompile.cli.main.chat.config.ChatConfig.getPassthroughAgentOrder())));
            return;
        }
        AgentCommandForwarder forwarder = new AgentCommandForwarder();
        AgentCommandForwarder.AgentCommand agentCmd = forwarder.mapSlashCommand(slashCmd, agentBinary, repl.getAgentName());
        if (agentCmd != null) {
            System.out.println(renderer.dim("  → " + agentCmd.label()));
            forwarder.executeWithRealtimeOutput(agentCmd);
        } else {
            System.out.println(renderer.dim("  Command not supported for agent: " + repl.getAgentName()));
        }
    }

    private void showLocalConfig() {
        ChatConfig chatConfig = repl.getChatConfig();
        if (chatConfig == null) {
            System.out.println("No chat configuration. Run /setup to configure.");
            return;
        }

        LinkedHashMap<String, String> configMap = new LinkedHashMap<>();
        configMap.put("Mode", renderer.cyan(chatConfig.getChatMode()));
        if ("passthrough".equals(chatConfig.getChatMode())) {
            configMap.put("Agent", renderer.cyan(chatConfig.getPassthroughAgent()));
            configMap.put("Style", chatConfig.isPassthroughManaged() ? "Kompile managed" : "Direct");
        } else {
            configMap.put("Provider", renderer.cyan(chatConfig.getProvider()));
            configMap.put("Model", renderer.cyan(chatConfig.getModel()));
            configMap.put("Base URL", chatConfig.resolveBaseUrl());
            configMap.put("API Key", chatConfig.getApiKey() != null ?
                    renderer.dim(chatConfig.getApiKey().substring(0, Math.min(4, chatConfig.getApiKey().length())) + "...") :
                    renderer.red("not set"));
        }
        configMap.put("Config file", chatConfig.getLoadedFrom() != null
                ? chatConfig.getLoadedFrom().toString()
                : "(in-memory)");

        System.out.println(ascii.panel("Chat Configuration", ascii.keyValueList(configMap), AsciiRenderer.ROUNDED, "blue"));
        System.out.println();
        System.out.println(renderer.dim("  /setup to reconfigure"));
    }

    // ========================================================================
    // Tools
    // ========================================================================

    private void listTools() {
        try {
            List<McpSseClient.ToolInfo> cachedTools = mcpClient.listTools();
            repl.setCachedTools(cachedTools);
            if (cachedTools.isEmpty()) {
                System.out.println("No MCP tools available.");
                return;
            }
            List<String> headers = List.of("Tool", "Description");
            List<List<String>> rows = new ArrayList<>();
            for (McpSseClient.ToolInfo tool : cachedTools) {
                rows.add(List.of(tool.getName(), truncate(tool.getDescription(), 55)));
            }
            System.out.println(ascii.sectionHeader("MCP Tools (" + cachedTools.size() + ")"));
            System.out.println(ascii.table(headers, rows));
        } catch (Exception e) {
            System.err.println("Error listing tools: " + e.getMessage());
        }
    }

    private void listLocalTools() {
        AgentConfig agent = chatAgent();
        System.out.println(ChatListings.tools(toolRegistry.getToolsForAgent(agent), agent.getName(), ascii));
        System.out.println();
        if (localMode) {
            System.out.println(renderer.dim("  /tool <name> [json]   invoke directly"));
        } else {
            System.out.println(renderer.dim("  /local-tool <name> [json]   invoke directly"));
            System.out.println(renderer.dim("  /agent-chat <message>       use via agentic loop"));
        }
    }

    /**
     * List available subagents for delegation via the task tool.
     */
    private void listSubagents() {
        List<AgentConfig> subagents = agentRegistry.getSubagents();

        if (subagents.isEmpty()) {
            System.out.println(renderer.yellow("  No subagents available for delegation."));
            System.out.println(renderer.dim("  Subagents can be added in ~/.kompile/agents/ or .kompile/agents/"));
            return;
        }

        List<String> headers = List.of("Agent", "Description", "Model");
        List<List<String>> rows = new ArrayList<>();

        for (AgentConfig subagent : subagents) {
            String desc = subagent.getDescription();
            if (desc != null && desc.length() > 50) {
                desc = desc.substring(0, 47) + "...";
            }
            String model = subagent.getModelHint() != null ? subagent.getModelHint() : "default";
            String customTag = subagent.isCustom() ? " [custom]" : "";

            rows.add(List.of(
                subagent.getName() + customTag,
                desc != null ? desc : "",
                model
            ));
        }

        String title = "Available Subagents (" + subagents.size() + ")";
        System.out.println(ascii.sectionHeader(title));
        System.out.println(ascii.table(headers, rows));
        System.out.println();
        System.out.println(renderer.dim("  Use in chat: \"task an explore-deep to analyze the codebase\""));
        System.out.println(renderer.dim("  Or via /task tool: delegate specific subtasks to specialized agents"));
    }

    /** Shared, JSON-safe routing to the read-only report; bare /stats retains live summary semantics. */
    public static ObjectNode toolStatsArguments(ObjectMapper mapper, String rest) {
        String question = rest == null ? "" : rest.trim();
        if (!question.contains("session:") && !question.contains("all sessions")) question += " this session";
        ObjectNode args = mapper.createObjectNode();
        args.put("topic", "tools");
        args.put("question", "tokens " + question.trim());
        return args;
    }

    /** Slash reports execute read-only owners directly, never a model or the generic tool renderer. */
    private void dashboardCommand(String command, String arguments) {
        try {
            if (command.equals("/timeline")) {
                repl.printDashboardTimeline(arguments);
                return;
            }
            DashboardCommands.Request request = DashboardCommands.parse(command, arguments);
            if (request.control() != null) {
                System.out.println(renderer.cyan("  " + repl.handleDashboardCommand(request.control())));
                return;
            }
            if (request.topic().equals("timeline")) {
                repl.printDashboardTimeline(request.question());
                return;
            }
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService,
                    repl.getWorkingDirectory(), toolRegistry);
            if (request.topic().equals("processes")) {
                context.checkPermission("read", "Read dashboard processes");
                System.out.println(DashboardCommands.present(request,
                        "Coverage: /processes owner snapshot; running work and source-limited recent completions, not historical paging.\n"
                                + "Timing aggregates cover recorded start/end times only; completions without an end time (outlived runs) are excluded.\n"
                                + statusBar.renderProcessPanel()));
                return;
            }
            String toolName = DashboardCommands.ownerTool(request);
            CliTool tool = toolRegistry == null ? null : toolRegistry.get(toolName);
            if (tool == null || (toolName.equals("insights") && !(tool instanceof InsightsTool))) {
                System.out.println("Dashboard report unavailable: " + toolName + " is not registered in this session.");
                return;
            }
            DashboardCommands.Report report;
            TerminalRenderer.SpinnerHandle spinner = renderer.startSpinner("dashboard-" + request.topic());
            try {
                // Only the tokens topic reads the conversation journal; resolving it for every topic
                // made each report fail in a session without a conversation activity service.
                report = DashboardCommands.report(request, arguments, tool, context,
                        request.topic().equals("tokens")
                                ? repl.getConversationActivityService().storage().conversationsRoot()
                                : null);
            } finally {
                spinner.stop();
            }
            System.out.println(report.text());
            repl.onDirectToolComplete(toolName, report.args().toString(), report.result());
        } catch (ToolExecutionException failure) {
            System.out.println(failure.isPermissionDenied()
                    ? renderer.renderToolCallDenied("dashboard", failure.getMessage())
                    : renderer.red("Dashboard report error: " + failure.getMessage()));
        } catch (Exception failure) {
            System.out.println(renderer.red("Dashboard: " + failure.getMessage()));
        }
    }

    private void resourceMonitorCommand(String arguments) {
        try {
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService,
                    repl.getWorkingDirectory(), toolRegistry);
            context.checkPermission("read", "Read live chat resource usage");
            if (resourceMonitor == null) {
                var tui = repl.getTui();
                var sampler = new ChatResourceSampler(repl.getWorkingDirectory(), sessionId, processManager);
                resourceMonitor = new ResourceMonitorCommands(sampler::sample, new ResourceMonitorCommands.View() {
                    private boolean firstUpdate;
                    public boolean available() { return tui.isStarted(); }
                    public boolean selected() { return ResourceMonitorCommands.VIEW_KEY.equals(tui.getContentViewKey()); }
                    public void show(String content) {
                        firstUpdate = true;
                        tui.showActivityView(ResourceMonitorCommands.VIEW_KEY, ResourceMonitorCommands.TITLE, content);
                        tui.scrollToTop();
                    }
                    public void update(String content) {
                        tui.updateActivityView(ResourceMonitorCommands.VIEW_KEY, ResourceMonitorCommands.TITLE, content);
                        if (firstUpdate) { tui.scrollToTop(); firstUpdate = false; }
                    }
                    public void hide() { tui.showMainView(); }
                }, (action, id) -> {
                    ToolContext mutation = new ToolContext(sessionId, chatAgent(), permissionService,
                            repl.getWorkingDirectory(), toolRegistry);
                    if (action.equals("embeddings")) {
                        mutation.checkPermission("subprocess_watchdog", "Stop idle folder embeddings");
                        return ai.kompile.cli.main.chat.tools.grounding.LocalEmbeddingRuntime.stopIdle(repl.getWorkingDirectory());
                    }
                    if (id.startsWith("watchdog:")) {
                        mutation.checkPermission("subprocess_watchdog", "Kill an explicitly selected local managed subprocess");
                        boolean killed = ai.kompile.cli.main.project.LocalSubprocessWatchdog.get()
                                .kill(id.substring("watchdog:".length()), "Confirmed /resource-monitor kill");
                        return killed ? "Managed subprocess stop requested: " + id : "No live local managed subprocess: " + id;
                    }
                    mutation.checkPermission("process", "Kill an explicitly selected chat-owned process");
                    return processManager.kill(id) ? "Process stop requested: " + id
                            : "Process is not running, not found, or owned by another session: " + id;
                });
            }
            String result = resourceMonitor.command(arguments);
            if (!result.isBlank()) System.out.println(result);
        } catch (Exception failure) {
            System.out.println(renderer.red("Resource monitor: " + failure.getMessage()));
        }
    }

    /** REPL teardown closes only explicitly opened report/follow resources. */
    public void closeDashboardReports() {
        if (resourceMonitor != null) {
            resourceMonitor.close();
            resourceMonitor = null;
        }
    }

    private void invokeLocalTool(String rest) {
        if (rest.isBlank()) {
            System.out.println("Usage: /tool <tool_name> [json_arguments]");
            System.out.println("Example: /tool read {\"file_path\":\"pom.xml\"}");
            System.out.println("Example: /tool glob {\"pattern\":\"**/*.java\"}");
            System.out.println("Example: /tool bash {\"command\":\"git status\"}");
            return;
        }

        String[] parts = rest.split("\\s+", 2);
        String toolName = parts[0];
        String argsJson = parts.length > 1 ? parts[1] : "{}";

        CliTool tool = toolRegistry.get(toolName);
        if (tool == null) {
            String unavailable = OptionalToolAvailability.unavailableMessage(toolName).orElse(null);
            if (unavailable != null) {
                System.err.println(renderer.yellow(unavailable));
            } else {
                System.err.println("Unknown local tool: " + toolName);
                System.out.println("Available: " + String.join(", ", toolRegistry.ids()));
            }
            return;
        }

        try {
            JsonNode args = objectMapper.readTree(argsJson);
            AgentConfig agent = chatAgent();

            Path workDir = Paths.get(System.getProperty("user.dir"));
            ToolContext ctx = new ToolContext(sessionId, agent, permissionService, workDir, toolRegistry);

            TerminalRenderer.SpinnerHandle spinner = renderer.startSpinner(toolName);
            ToolResult result = toolRegistry.execute(toolName, args, ctx);
            spinner.stop();

            System.out.println(renderer.renderToolCallComplete(toolName, argsJson, result));
            repl.onDirectToolComplete(toolName, argsJson, result);
        } catch (ToolExecutionException e) {
            if (e.isPermissionDenied()) {
                System.out.println(renderer.renderToolCallDenied(toolName, e.getMessage()));
            } else {
                System.err.println(renderer.red("Tool error: " + e.getMessage()));
            }
        } catch (Exception e) {
            System.err.println(renderer.red("Error: " + e.getMessage()));
        }
    }

    private void listLocalAgents() {
        System.out.println(ChatListings.agents(agentRegistry, repl.getLocalAgentName(),
                WorkflowSessionContext.current(), repl != null ? repl.getChatConfig() : null, renderer, ascii));
        System.out.println();
        String switchCmd = localMode ? "/agent <name>" : "/local-agent <name>";
        System.out.println(renderer.dim("  Switch with: " + switchCmd));
    }

    // ========================================================================
    // Model switching
    // ========================================================================

    private void handleThinkingCommand(String rest) {
        ChatConfig config = repl.getChatConfig();
        if (!localMode || config == null) {
            ChatCompleter.printAbove("Thinking/effort is only configurable in local standard chat.");
            return;
        }
        List<SetupWizard.ThinkingOption> options = SetupWizard.thinkingOptions(
                config.getProvider(), config.getModel(), null, config, liveDiscovery(config));
        if (rest.isBlank() || "status".equalsIgnoreCase(rest)) {
            ChatCompleter.printAbove("Thinking/effort: " + (config.getThinking() == null
                    ? "provider/model default" : config.getThinking()));
            ChatCompleter.printAbove("Use /thinking default or a supported value: " + options.stream()
                    .map(option -> option.value().isEmpty() ? "default" : option.value())
                    .collect(java.util.stream.Collectors.joining(", ")));
            return;
        }
        String requested = "default".equalsIgnoreCase(rest) ? "" : rest;
        String canonical = options.stream().map(SetupWizard.ThinkingOption::value)
                .filter(value -> value.equalsIgnoreCase(requested)).findFirst().orElse(null);
        if (canonical == null && !requested.isEmpty()) {
            ChatCompleter.printAbove("Unsupported thinking/effort for this provider/model; no change was made. Use /thinking.");
            return;
        }
        config.setThinking(requested.isEmpty() ? null : canonical);
        try {
            config.saveLoadedOrGlobal();
        } catch (java.io.IOException error) {
            ChatCompleter.printAbove(renderer.yellow(
                    "Thinking/effort changed for this session, but could not be saved: " + error.getMessage()));
        }
        repl.refreshModelDisplay();
        ChatCompleter.printAbove("Thinking/effort: " + (config.getThinking() == null
                ? "provider/model default" : config.getThinking()));
        if (config.useUltracode()) ChatCompleter.printAbove("Ultracode overrides this effort while enabled.");
    }

    private void handleFastModeCommand(String rest) {
        String action = rest.toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("", "on", "off", "status").contains(action)) {
            ChatCompleter.printAbove("Usage: /fast [on|off|status] (no argument toggles)");
            return;
        }
        ChatConfig config = repl.getChatConfig();
        if (!localMode || config == null) {
            ChatCompleter.printAbove("Fast mode is only configurable in local standard chat.");
            return;
        }
        // Always allow clearing an old preference, even after eligibility changes.
        if (!config.supportsFastMode() && !"off".equals(action)) {
            ChatCompleter.printAbove("Fast mode is not supported for the selected provider/model. Use /model.");
            return;
        }
        if (!"status".equals(action)) {
            config.setFastMode("on".equals(action) || (action.isEmpty() && !config.isFastMode()));
            try {
                config.saveLoadedOrGlobal();
            } catch (java.io.IOException error) {
                ChatCompleter.printAbove(renderer.yellow(
                        "Fast mode changed for this session, but could not be saved: " + error.getMessage()));
            }
            repl.refreshModelDisplay();
        }
        ChatCompleter.printAbove("Fast mode " + (config.isFastMode() ? "ON (requested)" : "OFF")
                + " — applies to subsequent requests; reasoning effort is unchanged.");
        ChatCompleter.printAbove(config.fastModeCapabilities().notice());
    }

    /** {@code /mcp}: the MCP servers of the Claude Code process serving this session. */
    private void handleMcpCommand(String rest) {
        ChatConfig config = repl.getChatConfig();
        DirectLlmClient client = repl.getDirectClient();
        if (!localMode || config == null || client == null || !config.isClaudeCliNative()) {
            ChatCompleter.printAbove("/mcp is only available on the Claude Code route "
                    + "(Anthropic signed in through Claude Code).");
            return;
        }
        McpSessionCommand.Servers servers = new McpSessionCommand.Servers() {
            @Override
            public List<ClaudeMcpServer> list(Duration timeout) throws IOException {
                return client.claudeMcpServers(timeout);
            }

            @Override
            public boolean reconnect(String name, Duration timeout) throws IOException {
                return client.reconnectClaudeMcpServer(name, timeout);
            }
        };
        new McpSessionCommand(servers, repl::processesRunForSession, messageHandler::hasActiveTurn,
                renderer, ChatCompleter::printAbove).run(rest);
    }

    private void handleUltracodeCommand(String rest) {
        String action = rest.toLowerCase(java.util.Locale.ROOT);
        if (!Set.of("", "on", "off", "status").contains(action)) {
            ChatCompleter.printAbove("Usage: /ultracode [on|off|status] (no argument toggles)");
            return;
        }
        ChatConfig config = repl.getChatConfig();
        if (!localMode || config == null) {
            ChatCompleter.printAbove("Ultracode is only configurable in local standard chat.");
            return;
        }
        // Always allow clearing an old preference, even after the route changes.
        if (!config.supportsUltracode() && !"off".equals(action)) {
            ChatCompleter.printAbove("Ultracode is only available on the Claude Code route "
                    + "(Anthropic signed in through Claude Code). Use /model.");
            return;
        }
        boolean enable = "on".equals(action) || (action.isEmpty() && !config.isUltracode());
        if (enable) {
            String unavailable = ultracodeUnavailableReason(config);
            if (unavailable != null) {
                ChatCompleter.printAbove(renderer.yellow(unavailable + " No change was made."));
                return;
            }
        }
        if (!"status".equals(action)) {
            config.setUltracode(enable);
            try {
                config.saveLoadedOrGlobal();
            } catch (java.io.IOException error) {
                ChatCompleter.printAbove(renderer.yellow(
                        "Ultracode changed for this session, but could not be saved: " + error.getMessage()));
            }
            repl.refreshModelDisplay();
        }
        ChatCompleter.printAbove("Ultracode " + (config.isUltracode() ? "ON (requested)" : "OFF")
                + " — applies to subsequent Claude Code turns; while on it replaces the effort level.");
        String notice = config.ultracodeCapabilities().notice();
        if (!notice.isBlank()) ChatCompleter.printAbove(notice);
    }

    /**
     * Live per-model check, like {@code /model <id>}: without the effort level
     * ultracode runs at, Claude Code silently starts at the model's highest
     * level instead, so the request is refused rather than mislabeled.
     */
    private static String ultracodeUnavailableReason(ChatConfig config) {
        String requires = config.ultracodeCapabilities().requiresEffort();
        String model = config.getModel();
        if (model == null || model.isBlank()) {
            return "Choose a model with /model first; ultracode needs one that offers " + requires + " effort.";
        }
        ModelDiscovery.Result discovery = liveDiscovery(config);
        if (!SetupWizard.ultracodeOptions(config.getProvider(), model, discovery).isEmpty()) {
            return null;
        }
        String detail = discovery.status() == ModelDiscovery.Status.SUCCESS ? ""
                : " Live discovery: " + (discovery.message().isBlank()
                        ? discovery.status().name().toLowerCase(java.util.Locale.ROOT) : discovery.message()) + ".";
        return "Ultracode needs a model that offers " + requires + " effort, and live discovery does not list it for "
                + model + "." + detail + " Use /model to pick one that does.";
    }

    /** The session provider's live catalog, retried once on a transient failure like the /model picker. */
    private static ModelDiscovery.Result liveDiscovery(ChatConfig config) {
        ModelDiscovery.Result discovery = SetupWizard.modelDiscovery(config.getProvider(), null, config);
        return ModelCatalogSelection.transientFailure(discovery)
                ? SetupWizard.refreshModelDiscovery(config.getProvider(), null, config) : discovery;
    }

    private void handleModelCommand(String rest) {
        if (!localMode) {
            System.out.println(renderer.dim("Model switching is only available in local mode."));
            return;
        }
        ChatConfig chatConfig = repl.getChatConfig();
        if (chatConfig == null) {
            System.out.println("No LLM configuration. Run /setup to configure.");
            return;
        }

        String ladderArgs = modelLadderArguments(rest);
        if (ladderArgs != null) {
            handleModelLadderCommand(ladderArgs, chatConfig);
            return;
        }
        if ("status".equals(rest)) {
            showModelStatus(chatConfig);
            return;
        }

        if (rest.isEmpty()) {
            repl.openModelProviderPicker();
            return;
        }

        repl.applyModelSelection(rest);
    }

    static String modelLadderArguments(String rest) {
        for (String name : List.of("ladder", "failover")) {
            if (rest.equals(name)) return "";
            if (rest.startsWith(name) && rest.length() > name.length()
                    && Character.isWhitespace(rest.charAt(name.length()))) return rest.substring(name.length()).trim();
        }
        return null;
    }

    /**
     * Manage the session failover ladder: the ordered models this session may
     * fall back to when the active one runs out of quota.
     *
     * <p>Edits persist to the most specific ladder layer the session loaded
     * (session, else project, else global), so a project default applies
     * everywhere while one session can override it.</p>
     */
    private void handleModelLadderCommand(String args, ChatConfig chatConfig) {
        SessionModelLadder ladder;
        try {
            ladder = SessionModelLadder.load(repl.getSessionId(), workingDirectoryOrDot());
        } catch (RuntimeException e) {
            System.out.println(renderer.red("  Cannot read the model ladder: " + e.getMessage()));
            return;
        }
        String[] parts = args.isBlank() ? new String[0] : args.split("\\s+");

        if (parts.length == 0) {
            repl.openModelFailoverWizard(ladder);
            return;
        }
        if ("status".equals(parts[0]) || "show".equals(parts[0]) || "list".equals(parts[0])) {
            renderLadder(ladder, chatConfig);
            return;
        }
        try {
            switch (parts[0]) {
                case "add" -> addLadderRung(ladder, parts, chatConfig);
                case "remove", "rm" -> {
                    if (parts.length < 2) {
                        System.out.println("  Usage: /model ladder remove <n>");
                        return;
                    }
                    if (!ladder.removeRung(Integer.parseInt(parts[1]))) {
                        System.out.println(renderer.yellow("  No rung " + parts[1] + "."));
                        return;
                    }
                    persistLadder(ladder);
                }
                case "clear" -> {
                    ladder.clearRungs();
                    persistLadder(ladder);
                    System.out.println(renderer.green("  ✓ Ladder cleared."));
                }
                case "order", "move" -> {
                    if (parts.length < 3) {
                        System.out.println("  Usage: /model ladder order <from> <to>");
                        return;
                    }
                    if (!ladder.moveRung(Integer.parseInt(parts[1]), Integer.parseInt(parts[2]))) {
                        System.out.println(renderer.yellow("  Rung index out of range."));
                        return;
                    }
                    persistLadder(ladder);
                }
                case "on", "off" -> {
                    ladder.setEnabled("on".equals(parts[0]));
                    persistLadder(ladder);
                    System.out.println(renderer.green("  ✓ Model failover ")
                            + ("on".equals(parts[0]) ? "enabled" : "disabled") + ".");
                }
                case "ratelimit" -> {
                    boolean on = parts.length > 1 && "on".equals(parts[1]);
                    ladder.setFailoverOnRateLimit(on);
                    persistLadder(ladder);
                    System.out.println(renderer.green("  ✓ Failover on rate limit: ")
                            + (on ? "on" : "off"));
                }
                default -> System.out.println("  Usage: /model ladder"
                        + " [status|show|add <provider>/<model> [--credential NAME] [--label TEXT] [--thinking LEVEL]"
                        + "|remove <n>|clear|order <from> <to>|on|off|ratelimit on|off]");
            }
        } catch (NumberFormatException e) {
            System.out.println(renderer.yellow("  Rung indices are numbers."));
        }
    }

    private void addLadderRung(SessionModelLadder ladder, String[] parts, ChatConfig chatConfig) {
        if (parts.length < 2) {
            System.out.println("  Usage: /model ladder add provider/model [--credential NAME] [--label TEXT] [--thinking LEVEL]");
            return;
        }
        String spec = parts[1];
        String provider = null;
        String model = spec;
        int slash = spec.indexOf('/');
        if (slash > 0) {
            provider = spec.substring(0, slash);
            model = spec.substring(slash + 1);
        }
        String credential = null;
        String label = null;
        String thinking = null;
        for (int i = 2; i < parts.length; i += 2) {
            if (i + 1 >= parts.length) {
                System.out.println(renderer.yellow("  Missing value for " + parts[i]));
                return;
            }
            switch (parts[i]) {
                case "--credential" -> credential = parts[i + 1];
                case "--label" -> label = parts[i + 1];
                case "--thinking" -> thinking = parts[i + 1];
                default -> {
                    System.out.println(renderer.yellow("  Unknown option: " + parts[i]));
                    return;
                }
            }
        }
        // PROVIDERS is the union chat itself treats as "a route this installation
        // knows": it contains the first-party routes (kompile, kompile-local,
        // custom) that ChatProviderRegistry does not describe, plus every
        // registered provider. Checking the registry alone rejected `custom`.
        if (provider != null && !ChatConfig.PROVIDERS.containsKey(provider)) {
            System.out.println(renderer.yellow("  Unknown provider: " + provider));
            return;
        }
        if (credential != null && provider != null) {
            String problem = ChatConfig.unusableCredentialReason(provider, credential);
            if (problem != null) {
                System.out.println(renderer.yellow("  " + problem));
                return;
            }
        }
        if (!ladder.addRung(new SessionModelLadder.ModelRung(provider, model, credential, label, thinking))) {
            System.out.println(renderer.yellow("  That rung is already in the ladder."));
            return;
        }
        persistLadder(ladder);
        System.out.println(renderer.green("  ✓ Added ")
                + renderer.cyan(provider == null ? model : provider + "/" + model)
                + (label != null ? renderer.dim(" (" + label + ")") : ""));
    }

    private void persistLadder(SessionModelLadder ladder) {
        try {
            ladder.save();
        } catch (Exception e) {
            System.out.println(renderer.red("  Could not save the ladder: " + e.getMessage()));
        }
    }

    private void renderLadder(SessionModelLadder ladder, ChatConfig chatConfig) {
        var rungs = ladder.rungs();
        System.out.println(renderer.bold("  Model failover ladder: ")
                + (ladder.enabled() ? renderer.green("on") : renderer.dim("off"))
                + renderer.dim(" · selection " + ladder.ordering().name().toLowerCase()
                + " · max " + ladder.maxRungsPerTurn() + "/turn"
                + " · rate-limit failover " + (ladder.failoverOnRateLimit() ? "on" : "off")));
        if (rungs.isEmpty()) {
            System.out.println(renderer.dim("  No rungs. Add one with"
                    + " /model ladder add <provider>/<model>."));
        } else {
            String activeProvider = chatConfig.getProvider();
            String activeCredential = chatConfig.getCredentialName();
            for (int i = 0; i < rungs.size(); i++) {
                SessionModelLadder.ModelRung rung = rungs.get(i);
                long cooling = ladder.cooldownRemainingMs(
                        rung.key(activeProvider, activeCredential));
                System.out.println("  " + (i + 1) + ". "
                        + renderer.cyan(ai.kompile.cli.main.chat.config.FailoverConfigWizard.describe(rung))
                        + (cooling > 0
                        ? renderer.yellow("  cooling down " + (cooling / 1000) + "s") : ""));
            }
        }
    }

    /** Show the active model and, when a failover is in effect, what it switched from. */
    private void showModelStatus(ChatConfig chatConfig) {
        System.out.println(renderer.bold("  Model: ") + renderer.cyan(chatConfig.getModel())
                + renderer.dim("  (" + chatConfig.getProvider() + ")"));
        try {
            SessionModelLadder ladder =
                    SessionModelLadder.load(repl.getSessionId(), workingDirectoryOrDot());
            ladder.activeRung().ifPresent(rung -> System.out.println(
                    renderer.yellow("  Failover active: ")
                            + renderer.cyan(rung.describe(chatConfig.getProvider()))
                            + renderer.dim(" — the configured primary is unchanged;"
                            + " /model ladder to edit.")));
            if (!ladder.history().isEmpty()) {
                SessionModelLadder.Swap last = ladder.history().get(ladder.history().size() - 1);
                System.out.println(renderer.dim("  Last switch: " + last.from() + " → " + last.to()
                        + " (" + last.reason() + ")"));
            }
        } catch (RuntimeException ignored) {
            // Status is advisory; a broken ladder file must not fail the command.
        }
    }


    // ========================================================================
    // Multimodal attachment handling (/image, /file, /attach)
    // ========================================================================

    private void handleAttachImage(String pathStr) {
        if (pathStr.isBlank()) {
            System.out.println("Usage: /image <path>");
            System.out.println("Attach an image to the next message. Ctrl+V pastes a clipboard image.");
            System.out.println("Supported: PNG, JPEG, GIF, WebP");
            return;
        }

        Path filePath = resolveAttachmentPath(pathStr);
        if (filePath == null) return;

        String mime = attachableMimeType(filePath);
        if (mime == null) return;
        if (!ChatAttachmentLoader.IMAGE_MIME_TYPES.contains(mime)) {
            System.out.println(renderer.yellow("  ⚠ Not a supported image type: " + filePath.getFileName()));
            System.out.println(renderer.dim("    Supported formats: PNG, JPEG, GIF, WebP"));
            return;
        }

        warnWhenModelLacksVision();
        pendingAttachments.add(new ChatRepl.PendingAttachment(filePath, mime, true));
        System.out.println(renderer.green("  ✓ Image attached: ") + renderer.cyan(filePath.getFileName().toString()));
        System.out.println(renderer.dim("    Type: " + mime + ", Size: " + formatFileSize(filePath)));
        System.out.println(renderer.dim("    Will be included with your next message."));
        if (repl != null) repl.previewAttachedImage(filePath);
    }

    private void handleAttachFile(String pathStr) {
        if (pathStr.isBlank()) {
            System.out.println("Usage: /file <path>");
            System.out.println("Attach a file to the next message.");
            System.out.println("Images are sent as vision inputs; text files are inlined; other files are passed by path.");
            return;
        }

        Path filePath = resolveAttachmentPath(pathStr);
        if (filePath == null) return;

        String mime = attachableMimeType(filePath);
        if (mime == null) return;
        boolean isImage = ChatAttachmentLoader.IMAGE_MIME_TYPES.contains(mime);

        if (isImage) {
            warnWhenModelLacksVision();
        }

        pendingAttachments.add(new ChatRepl.PendingAttachment(filePath, mime, isImage));
        String typeLabel = isImage ? "Image" : "File";
        System.out.println(renderer.green("  ✓ " + typeLabel + " attached: ") + renderer.cyan(filePath.getFileName().toString()));
        System.out.println(renderer.dim("    Type: " + mime + ", Size: " + formatFileSize(filePath)));
        System.out.println(renderer.dim("    Will be included with your next message."));
        if (isImage && repl != null) repl.previewAttachedImage(filePath);
    }

    private void showPendingAttachments() {
        if (pendingAttachments.isEmpty()) {
            System.out.println(renderer.dim("  No pending attachments."));
            System.out.println(renderer.dim("  Use /image <path> or /file <path> to attach files."));
            return;
        }

        System.out.println(renderer.bold("  Pending Attachments:"));
        for (int i = 0; i < pendingAttachments.size(); i++) {
            ChatRepl.PendingAttachment att = pendingAttachments.get(i);
            String kind = att.isImage() ? "image" : "file";
            System.out.printf("  %d. %s %s (%s)%n", i + 1, renderer.bold(kind),
                    renderer.cyan(att.path().getFileName().toString()), att.mimeType());
        }
        System.out.println(renderer.dim("  These will be sent with your next message."));
        System.out.println(renderer.dim("  Send a message or use /attachments to review."));
    }

    // Attachment helper utilities

    private void warnWhenModelLacksVision() {
        if (repl == null || repl.getChatConfig() == null) return;
        textOnlyModelWarning(agenticLoop).ifPresent(warning -> {
            System.out.println(renderer.yellow("  ⚠ " + warning));
            System.out.println(renderer.dim("    Switch with /model, or drop the image and describe it instead."));
        });
    }

    /**
     * Vision warning shared by every way an image joins a message: /image, /file, a
     * Ctrl+V chip and a bare image path. It asks the source a turn uses: the serving
     * status for a staged local model, else the catalogs. Known text-only models warn up
     * front; unknown models stay silent — the provider's error surfaces on send, and
     * guessing would block valid custom models.
     */
    static Optional<String> textOnlyModelWarning(AgenticChatLoop loop) {
        if (loop == null) return Optional.empty();
        Optional<Boolean> vision = loop.imageInputSupport();
        if (vision.isEmpty() || vision.get()) return Optional.empty();
        return Optional.of("Model '" + loop.activeModel() + "' is text-only — it will reject image attachments.");
    }

    Path resolveAttachmentPath(String pathStr) {
        Path filePath = Paths.get(pathStr);
        if (!filePath.isAbsolute()) {
            filePath = Paths.get(System.getProperty("user.dir")).resolve(filePath);
        }
        if (!Files.exists(filePath)) {
            System.out.println(renderer.yellow("  ⚠ File not found: " + pathStr));
            return null;
        }
        if (!Files.isRegularFile(filePath)) {
            System.out.println(renderer.yellow("  ⚠ Not a file: " + pathStr));
            return null;
        }
        return filePath;
    }

    /**
     * The type the gate a headless {@code --attachment} applies gives a file, or null after
     * printing why it refused the file (over 5 MiB, or an image type no route carries).
     */
    private String attachableMimeType(Path filePath) {
        try {
            return ChatAttachmentLoader.attachableMimeType(filePath);
        } catch (IOException e) {
            System.out.println(renderer.yellow("  ⚠ " + e.getMessage()));
            return null;
        }
    }

    static String detectImageMimeType(Path path) {
        return ChatAttachmentLoader.imageMimeType(path);
    }

    static String formatFileSize(Path path) {
        try {
            long size = Files.size(path);
            if (size < 1024) return size + " B";
            if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
            return String.format("%.1f MB", size / (1024.0 * 1024.0));
        } catch (Exception e) {
            return "unknown";
        }
    }

    // ========================================================================
    // Agent switching
    // ========================================================================

    private void switchLocalAgent(String name) {
        if (name.isBlank()) {
            System.out.println("Current local agent: " + repl.getLocalAgentName());
            System.out.println("Usage: /agent <name>");
            return;
        }

        AgentConfig agent = agentRegistry.get(name.trim());
        if (agent == null) {
            System.err.println("Unknown agent: " + name);
            return;
        }
        if (agent.isSubagent()) {
            System.err.println("Cannot switch to subagent '" + name + "'. Use a primary agent.");
            return;
        }

        repl.setLocalAgentName(name.trim());
        // The loop's agent config is the one the turn, compaction and model
        // routing read, so it switches too; the chat no longer runs as a role.
        if (agenticLoop != null) {
            agenticLoop.setAgentConfig(agent);
        }
        if (roleManager != null) {
            roleManager.clearActiveRole();
        }
        if (sessionMetrics != null) {
            sessionMetrics.setAgentName(agent.getName());
            sessionMetrics.setActiveRole(null);
        }
        chatHistory.logSystem("Switched local agent to: " + repl.getLocalAgentName());
        System.out.println("Switched local agent to: " + repl.getLocalAgentName());
    }

    /** The chat's agent, an agent or a role: the one its turns run as. */
    private AgentConfig chatAgent() {
        AgentConfig agent = agenticLoop != null ? agenticLoop.getCurrentAgentConfig() : null;
        if (agent == null) {
            agent = agentRegistry.get(repl.getLocalAgentName());
        }
        return agent != null ? agent : agentRegistry.getDefault();
    }

    // ========================================================================
    // Skill execution
    // ========================================================================

    private void executeSkill(SkillRegistry.SkillInvocation invocation) {
        SkillConfig skill = invocation.skill();
        String args = invocation.arguments();
        repl.initializeSessionTitleFromPrompt("/" + skill.getName()
                + (args.isBlank() ? "" : " " + args));
        chatHistory.logSystem("Executing skill: /" + skill.getName()
                + (args.isBlank() ? "" : " " + args));
        messageHandler.handleChatMessage(invocation.prompt());
    }

    private void listSkills() {
        List<String> categories = skillRegistry.categories();
        List<String> headers = List.of("Skill", "Category", "Description", "Type");
        List<List<String>> rows = new ArrayList<>();

        for (String category : categories) {
            for (SkillConfig skill : skillRegistry.getByCategory(category)) {
                String type = skill.isBuiltIn() ? renderer.dim("built-in") : renderer.cyan("custom");
                rows.add(List.of("/" + skill.getName(), category, skill.getDescription(), type));
            }
        }

        System.out.println(ascii.sectionHeader("Skills"));
        System.out.println(ascii.table(headers, rows));
        System.out.println();
        System.out.println(renderer.dim("  Usage: /<skill> [args]  (e.g. /commit -m \"fix auth bug\")"));
        System.out.println(renderer.dim("  Custom skills: ~/.kompile/skills/ or .kompile/skills/"));
    }

    // ========================================================================
    // Role management
    // ========================================================================

    private void manageRoles() {
        RoleWizard wizard = new RoleWizard(roleManager, this::applyRoleToChat);
        wizard.run();
    }

    private Path workingDirectoryOrDot() {
        return repl != null && repl.getWorkingDirectory() != null
                ? repl.getWorkingDirectory() : Path.of(".");
    }

    private void showCurrentRole() {
        String activeRole = roleManager.getActiveRoleName();
        System.out.println();
        System.out.println(ascii.sectionHeader("Current Role"));
        System.out.println();

        if (activeRole == null) {
            System.out.println("  No role currently active");
            System.out.println("  Using agent: " + renderer.cyan(chatAgent().getName()));
        } else {
            RoleConfig role = roleManager.getRole(activeRole);
            if (role != null) {
                System.out.println("  Role: " + renderer.cyan(role.getName()));
                System.out.println("  Display Name: " + role.getDisplayName());
                System.out.println("  Category: " + role.getCategory());
                System.out.println("  Description: " + role.getDescription());
                System.out.println();
                System.out.println(renderer.dim("  Use /role <name> to switch roles"));
                System.out.println(renderer.dim("  Use /roles to manage roles"));
            }
        }
        System.out.println();
    }

    private void assignRole(String roleName) {
        RoleConfig role = roleManager.setActiveRole(roleName);
        if (role == null) {
            System.out.println();
            System.out.println(renderer.yellow("  Role not found: ") + roleName);
            System.out.println(renderer.dim("  Use /roles to see available roles"));
            System.out.println();
            return;
        }

        String previousAgent = applyRoleToChat(role);

        System.out.println();
        System.out.println(renderer.green("  ✓ Role assigned: ") + renderer.cyan(role.getName()));
        System.out.println("  " + role.getDisplayName() + renderer.dim(" - " + role.getDescription()));
        System.out.println();
        System.out.println(renderer.dim("  Agent changed from " + previousAgent + " to " + role.getName()));
        System.out.println(renderer.dim("  The agent will now use this role's system prompt"));
        System.out.println();
    }

    /**
     * Make an activated role the chat's agent on every route: each turn builds
     * its prompt, tools and compaction from it. A server-mode turn carries that
     * prompt to the server agent, which stays the one the user chose (a bare
     * role name is not a server agent). {@code /role}, the role wizard and this
     * chat's own {@code role_manager} tool all apply a role here; one activated
     * during a turn applies from the next turn.
     *
     * @return the chat's agent before the role
     */
    private String applyRoleToChat(RoleConfig role) {
        String previousAgent = chatAgent().getName();
        AgentConfig roleAgent = role.toAgentConfig();
        repl.setLocalAgentName(roleAgent.getName());
        agenticLoop.setAgentConfig(roleAgent);
        chatHistory.logSystem("Role assigned: " + role.getName()
                + " (agent changed from " + previousAgent + ")");
        sessionMetrics.setAgentName(roleAgent.getName());
        sessionMetrics.setActiveRole(role.getName());
        return previousAgent;
    }

    // ========================================================================
    // Permissions
    // ========================================================================

    private void handlePermissions(String rest) {
        if (rest.isBlank() || "list".equalsIgnoreCase(rest.trim())) {
            AgentConfig agent = chatAgent();

            Map<String, String> descriptions = new TreeMap<>();
            for (CliTool tool : toolRegistry.all()) {
                String permissionKey = tool.permissionKey();
                if (permissionKey == null || permissionKey.isBlank()) {
                    continue;
                }
                String description = tool.description() == null
                        ? ""
                        : tool.description().replaceAll("\\s+", " ").trim();
                if (description.length() > 64) {
                    description = description.substring(0, 61) + "...";
                }
                descriptions.putIfAbsent(permissionKey, description);
            }
            descriptions.putIfAbsent("external_directory", "Access paths outside the working directory");
            descriptions.putIfAbsent("hooks", "Configure and execute automatic tool-hook shell commands");

            List<String> permHeaders = List.of("Permission key", "Level", "Description");
            List<List<String>> permRows = new ArrayList<>();
            for (Map.Entry<String, String> entry : descriptions.entrySet()) {
                PermissionService.PermissionLevel level =
                        permissionService.getEffectiveLevel(agent, entry.getKey());
                String renderedLevel = switch (level) {
                    case ALLOW -> renderer.green("allow");
                    case DENY -> renderer.red("deny");
                    case ASK -> renderer.yellow("ask");
                };
                permRows.add(List.of(entry.getKey(), renderedLevel, entry.getValue()));
            }

            System.out.println(ascii.sectionHeader("Tool Permissions"));
            System.out.println(ascii.table(permHeaders, permRows));
            System.out.println();
            System.out.println(renderer.dim("  /permissions <key> <allow|deny|ask>"));
            System.out.println(renderer.dim("  /permissions allow-all   /permissions reset"));
            return;
        }

        String[] parts = rest.trim().split("\\s+", 2);
        if ("allow-all".equalsIgnoreCase(parts[0])) {
            permissionService.allowAll();
            System.out.println("All current and future tool permissions are allowed for this session.");
            return;
        }
        if ("reset".equalsIgnoreCase(parts[0])) {
            permissionService.resetSessionOverrides();
            System.out.println("Permission choices reset. MCP tools default to allow; explicit agent rules still apply.");
            return;
        }

        if (parts.length < 2) {
            System.out.println("Usage: /permissions <key> <allow|deny|ask>");
            return;
        }

        String key = parts[0];
        String level = parts[1].trim().toUpperCase(Locale.ROOT);
        try {
            PermissionService.PermissionLevel pl = PermissionService.PermissionLevel.valueOf(level);
            permissionService.setUserOverride(key, pl);
            System.out.println("Set " + key + " = " + level.toLowerCase(Locale.ROOT)
                    + " for this session.");
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid level: " + parts[1] + ". Use allow, deny, or ask.");
        }
    }

    // ========================================================================
    // Todos and plan mode
    // ========================================================================

    /**
     * /progress-reports [n] and /progress-reports-subagents [n]: the newest n progress reports
     * of this session (default 1), or only those posted by task subagents.
     */
    private void showProgressReports(String rest, boolean subagentsOnly) {
        ProgressTool.CommandResult result = ProgressTool.command(rest, sessionId, subagentsOnly);
        System.out.println(result.valid() ? result.text() : renderer.yellow(result.text()));
    }

    private void showTodos() {
        List<TodoWriteTool.TodoItem> todos =
                TodoWriteTool.getTodos(sessionId, repl.getWorkingDirectory());
        if (todos.isEmpty()) {
            System.out.println("No tasks in the current session.");
            return;
        }

        System.out.println(renderer.renderTodoList(todos));
    }

    /**
     * Filtered /todos variants. "ongoing" = pending + in_progress (open work);
     * "completed" and "canceled" map 1:1 to those statuses.
     */
    private void showTodosFiltered(String filter) {
        List<TodoWriteTool.TodoItem> todos =
                TodoWriteTool.getTodos(sessionId, repl.getWorkingDirectory());
        if (todos.isEmpty()) {
            System.out.println("No tasks in the current session.");
            return;
        }

        List<TodoWriteTool.TodoItem> filtered = TodoWriteTool.view(todos, filter);

        if (filtered.isEmpty()) {
            System.out.println(renderer.dim("No " + filter + " tasks in the current session."));
            return;
        }

        System.out.println(renderer.renderTodoList(filtered));
    }

    private void togglePlanMode(String arg) {
        if (arg == null || arg.isBlank()) {
            boolean current = agenticLoop.isPlanningMode();
            System.out.println("Planning mode: " + (current ? renderer.green("on") : renderer.dim("off")));
            System.out.println();
            System.out.println(renderer.dim("  When enabled, the agent first creates a read-only plan"));
            System.out.println(renderer.dim("  using todowrite, then executes after approval."));
            System.out.println();
            System.out.println("  Usage: " + renderer.cyan("/plan on") + "  or  " + renderer.cyan("/plan off"));
            return;
        }

        String normalizedArg = arg.toLowerCase().trim();
        switch (normalizedArg) {
            case "on":
            case "enable":
            case "true":
                agenticLoop.setPlanningMode(true);
                System.out.println(renderer.green("  ✓ Planning mode enabled"));
                System.out.println(renderer.dim("    Next message will go through plan → approve → execute flow."));
                chatHistory.logSystem("Planning mode enabled");
                break;
            case "off":
            case "disable":
            case "false":
                agenticLoop.setPlanningMode(false);
                System.out.println(renderer.yellow("  ○ Planning mode disabled"));
                System.out.println(renderer.dim("    Messages will go directly to the agentic loop."));
                chatHistory.logSystem("Planning mode disabled");
                break;
            default:
                System.out.println("Usage: " + renderer.cyan("/plan on") + " | " + renderer.cyan("/plan off"));
                break;
        }
    }

    // ========================================================================
    // MCP tool invocation
    // ========================================================================

    private void invokeTool(String rest) {
        if (rest.isBlank()) {
            System.out.println("Usage: /tool <tool_name> [json_arguments]");
            System.out.println("Example: /tool get_document_count");
            System.out.println("Example: /tool rag_query {\"query\":\"what is kompile?\",\"maxResults\":3}");
            return;
        }

        String[] parts = rest.split("\\s+", 2);
        String toolName = parts[0];
        String argsJson = parts.length > 1 ? parts[1] : null;

        try {
            String result = mcpClient.callTool(toolName, argsJson);
            try {
                JsonNode json = objectMapper.readTree(result);
                System.out.println(objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(json));
            } catch (Exception e) {
                System.out.println(result);
            }
        } catch (Exception e) {
            System.err.println("Error invoking tool '" + toolName + "': " + e.getMessage());
        }
    }

    // ========================================================================
    // Status
    // ========================================================================

    private void printStatus() {
        LinkedHashMap<String, String> statusMap = new LinkedHashMap<>();

        ChatConfig chatConfig = repl.getChatConfig();

        if (localMode) {
            statusMap.put("Mode", renderer.cyan("local (direct LLM)"));
            if (chatConfig != null) {
                statusMap.put("Provider", chatConfig.getProvider());
                statusMap.put("Model", chatConfig.getModel());
                // Resolved the way a turn resolves them: the serving status for a staged
                // local model, else the catalogs.
                Optional<Boolean> vision = agenticLoop.imageInputSupport();
                int ctx = agenticLoop.resolvedContextWindowTokens();
                statusMap.put("Vision", vision.isEmpty() ? renderer.dim("unknown")
                        : vision.get() ? renderer.green("supported") : renderer.dim("not supported"));
                boolean claudeCodeCompacts = agenticLoop.claudeCodeCompactsSession();
                statusMap.put(claudeCodeCompacts ? "Context budget" : "Context window", String.format("%,d tokens", ctx));
                // Kompile's history does not describe a Claude Code session: the
                // session holds tool output the history never sees, and Claude Code
                // compacts it without compacting the history.
                long used = claudeCodeCompacts ? agenticLoop.lastReportedInputTokens()
                        : Math.max(agenticLoop.estimateConversationTokens(),
                                agenticLoop.lastReportedInputTokens());
                if (used > 0 && ctx > 0) {
                    long pct = Math.min(100, used * 100 / ctx);
                    String usage = String.format("~%,d tokens (%d%%)", used, pct);
                    statusMap.put("Context used", pct >= 80 ? renderer.yellow(usage
                            + (claudeCodeCompacts ? " — Claude Code compacts automatically"
                                    : " — /compact recommended")) : usage);
                }
            }
            statusMap.put("Session", sessionId);
            statusMap.put("Local agent", renderer.cyan(repl.getLocalAgentName()));
            statusMap.putAll(agenticLoop.contextInventory());
            if (!pendingAttachments.isEmpty()) {
                statusMap.put("Attachments", renderer.yellow(pendingAttachments.size() + " pending"));
            }
            statusMap.put("Transcript", chatHistory.getTranscriptFile().toString());
            statusMap.put("Working dir", System.getProperty("user.dir"));
            statusMap.put("Local tools", toolRegistry.ids().size() + " available");
        } else {
            boolean connected = mcpClient.isConnected();
            statusMap.put("Mode", renderer.green("server"));
            statusMap.put("Connection", connected ? renderer.green("● connected") : renderer.red("● disconnected"));
            statusMap.put("Server", repl.getBaseUrl());
            statusMap.put("Session", sessionId);
            statusMap.put("Server agent", renderer.cyan(repl.getAgentName()));
            statusMap.put("Local agent", renderer.cyan(repl.getLocalAgentName()));
            statusMap.put("RAG", repl.isRagEnabled() ? renderer.green("enabled") : renderer.dim("disabled"));
            statusMap.put("Transcript", chatHistory.getTranscriptFile().toString());
            statusMap.put("Working dir", System.getProperty("user.dir"));
            List<McpSseClient.ToolInfo> cachedTools = repl.getCachedTools();
            if (cachedTools != null) {
                statusMap.put("MCP tools", cachedTools.size() + " available");
            }
            statusMap.put("Local tools", toolRegistry.ids().size() + " available");
        }

        appendPeerAndExternalSourceStatus(statusMap);

        System.out.println(ascii.panel("Status", ascii.keyValueList(statusMap), AsciiRenderer.ROUNDED, "blue"));
        System.out.println();
        ChatMemory chatMemory = repl.getChatMemory();
        if (chatMemory != null) {
            System.out.println(chatMemory.getStatus());
        }
    }

    private void appendPeerAndExternalSourceStatus(LinkedHashMap<String, String> statusMap) {
        Path khome = KompileHome.homeDirectory().toPath();
        Path workDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        try {
            PeerConnectivityInspector.Snapshot peerSnap = PeerConnectivityInspector.inspect(khome, true);
            String summary = peerSnap.formatCompactSummary();
            if (peerSnap.listener().listening() || peerSnap.reachableCount() > 0) {
                statusMap.put("Peers", renderer.green(summary));
            } else if (peerSnap.unreachableCount() > 0) {
                statusMap.put("Peers", renderer.yellow(summary));
            } else {
                statusMap.put("Peers", renderer.dim(summary));
            }
        } catch (Exception ignored) {
            // Peer inspection is best-effort for /status.
        }
        try {
            HarnessSourceRegistry sourceRegistry = new HarnessSourceRegistry(khome, workDir);
            List<String> labels = new ArrayList<>();
            for (HarnessSourceRegistry.DiscoveredBackend d : sourceRegistry.discoverExternalHarnesses(null)) {
                labels.add(d.suggestedName() + " (" + String.join("+", d.components()) + ")");
            }
            for (HarnessSourceRegistry.DiscoveredBackend d : sourceRegistry.discoverIntegrations(null)) {
                labels.add(d.suggestedName() + " (" + d.type() + ")");
            }
            if (!labels.isEmpty()) {
                statusMap.put("External sources", renderer.cyan(String.join(", ", labels)));
            }
        } catch (Exception ignored) {
            // External harness & integration discovery is best-effort for /status.
        }
    }

    // ========================================================================
    // History / sessions
    // ========================================================================

    private void showHistory() {
        try {
            ObjectNode args = objectMapper.createObjectNode();
            args.put("sessionId", sessionId);
            args.put("lastN", 20);
            String rawResult = mcpClient.callTool("get_chat_history", args);

            try {
                com.fasterxml.jackson.databind.JsonNode json = objectMapper.readTree(rawResult);
                com.fasterxml.jackson.databind.JsonNode messages = json.path("messages");
                int total = json.path("totalMessages").asInt(0);

                if (!messages.isArray() || messages.isEmpty()) {
                    System.out.println("No messages in server session.");
                    System.out.println("(Use /transcript to view the local conversation log)");
                    return;
                }

                System.out.println("Server history (" + messages.size() + " of " + total + " messages):");
                System.out.println("---");
                for (com.fasterxml.jackson.databind.JsonNode msg : messages) {
                    String role = msg.path("role").asText("unknown");
                    String content = msg.path("content").asText("");
                    String label = role.toUpperCase().contains("USER") ? "You" : "Assistant";
                    System.out.println(label + ": " + content);
                    System.out.println("---");
                }
            } catch (Exception e) {
                System.out.println(rawResult);
            }
        } catch (Exception e) {
            System.err.println("Error fetching history: " + e.getMessage());
        }
    }

    private void showTranscript() {
        try {
            String transcript = chatHistory.readTranscript();
            if (transcript == null || transcript.isBlank()) {
                System.out.println("Transcript is empty.");
            } else {
                System.out.println(transcript);
            }
        } catch (Exception e) {
            System.err.println("Error reading transcript: " + e.getMessage());
        }
    }

    /**
     * /cost reads every usage journal in range plus the chat ledgers and Claude Code logs behind
     * them — seconds on a busy week — so it runs off the prompt, bound to this chat's session, and
     * prints above the input when ready. The chat stays usable meanwhile.
     */
    private void runCostReportInBackground(String rest) {
        var workingDirectory = repl.getWorkingDirectory();
        String chat = sessionId;
        ChatCompleter.printAbove(renderer.dim("  /cost: computing in the background; the report prints here when ready."));
        Thread worker = new Thread(ChatSessionContext.current().wrap(() -> {
            String report;
            try {
                report = UsageCostCommand.chatReport(rest, workingDirectory, chat);
            } catch (RuntimeException e) {
                String message = e.getMessage() == null || e.getMessage().isBlank()
                        ? e.getClass().getSimpleName() : e.getMessage();
                report = renderer.red("  /cost failed: " + message);
            }
            ChatCompleter.printAbove(report.stripTrailing());
        }), "cost-report");
        worker.setDaemon(true);
        worker.start();
    }

    private void copyLatestResponse(String rest) {
        if (rest != null && !rest.isBlank()) {
            ChatCompleter.printAbove("Usage: /copy");
            return;
        }
        Optional<String> latest = chatHistory.latestAssistantMessage();
        if (latest.isEmpty()) {
            ChatCompleter.printAbove("No assistant response is available to copy.");
            return;
        }
        String text = latest.get();
        ChatCompleter.printAbove(ClipboardUtil.describe(
                ClipboardUtil.copyToClipboard(text, repl.getActiveTerminal()), text.length()));
    }

    private void listConversations() {
        List<ChatHistory.ConversationSummary> conversations = ChatHistory.listConversations();
        System.out.println(ChatListings.conversations(conversations, sessionId, renderer, ascii));
        if (conversations.isEmpty()) return;
        System.out.println();
        System.out.println(renderer.dim("  Resume: kompile chat --resume <session-id>"));
    }

    // ========================================================================
    // Compact
    // ========================================================================

    private void handleCompact(String focusInstruction) {
        if (!agenticLoop.supportsForceCompact()) {
            ChatCompleter.printAbove(renderer.yellow("  /compact requires local mode."));
            ChatCompleter.printAbove(renderer.dim("  In server mode, use /clear to reset the server session, "
                    + "or run kompile chat in local mode for LLM-based compaction."));
            return;
        }

        int entriesBefore = agenticLoop.conversationEntryCount();
        if (entriesBefore == 0) {
            ChatCompleter.printAbove(renderer.dim(
                    "  Nothing to compact — conversation is empty."));
            return;
        }

        // Dispatch through the turn lifecycle instead of running inline: the
        // reservation closes the race where a turn (foreground or backgrounded)
        // starts between this check and the LLM call, and the registered worker
        // stays interruptible — an inline reader-thread call deadlocks the
        // session because requestCancel() cannot reach it.
        final String focus = focusInstruction;
        boolean accepted = messageHandler.dispatchMaintenanceTurn(() -> {
            runCompactOnTurnThread(focus);
        }, "compact-dispatch");
        if (!accepted) {
            // printAbove, not System.out: the managed TUI owns the terminal, and
            // raw stdout paints straight over the user's input row.
            ChatCompleter.printAbove(renderer.yellow(
                    "  /compact is available after the active turn finishes."));
            ChatCompleter.printAbove(renderer.dim(
                    "  Mid-tool compaction would break provider function-call/result linkage."));
        }
    }

    private void runCompactOnTurnThread(String focusInstruction) {
        String requested = focusInstruction == null ? "" : focusInstruction.strip();
        if (requested.equals("reviewed") || requested.startsWith("reviewed ")) {
            try {
                ChatCompleter.printAbove(agenticLoop.reviewedCompact(requested.substring("reviewed".length()).strip()));
            } catch (Exception failure) {
                ChatCompleter.printAbove(renderer.yellow("  Reviewed retirement refused: " + failure.getMessage()));
            }
            return;
        }
        // Runs on the compact worker while the REPL prompt is live. All rendering
        // goes through CompactionProgressIndicator: one replaceable transcript
        // block in the managed TUI (animated in place, never inside the input
        // row) or a single-line fallback on unmanaged surfaces.
        int tokensBefore = agenticLoop.estimateConversationTokens();
        int entriesBefore = agenticLoop.conversationEntryCount();
        if (entriesBefore == 0) {
            ChatCompleter.printAbove(renderer.dim(
                    "  Nothing to compact — conversation is empty."));
            return;
        }

        CompactionProgressIndicator progress = null;
        try {
            progress = CompactionProgressIndicator.start(
                    "compact:" + System.nanoTime(), renderer, entriesBefore, tokensBefore,
                    ChatCompleter::printAbove,
                    label -> ChatCompleter.setActivity(label));
            progress.phase("Summarizing conversation");
            AgenticChatLoop.ForceCompactResult result =
                    agenticLoop.forceCompact(focusInstruction, progress);
            switch (result.getStatus()) {
                case OK:
                    progress.complete(result.getTokensBefore(), result.getTokensAfter(),
                            result.getPreservedTurns());
                    chatHistory.logSystem("Context compacted · portable history estimate: ~"
                            + result.getTokensBefore() + " → ~" + result.getTokensAfter()
                            + " tokens; provider context not measured.");
                    break;
                case NOOP:
                    progress.noop(result.getMessage());
                    break;
                case UNSUPPORTED:
                    progress.unsupported(result.getMessage());
                    break;
                case FAILED:
                    progress.failed(result.getMessage());
                    break;
            }
        } catch (Exception e) {
            String message = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            if (progress != null && !progress.isFinished()) {
                progress.failed("/compact failed: " + message);
            } else {
                ChatCompleter.printAbove(renderer.red("  ✗ /compact failed: " + message));
            }
        } finally {
            if (progress != null) {
                progress.abandonIfActive(null);
            }
        }
    }

    private void handleAutoCompact(String arguments) {
        ChatConfig config = repl.getChatConfig();
        if (!localMode || config == null || !agenticLoop.supportsForceCompact()) {
            ChatCompleter.printAbove(renderer.yellow("  /auto-compact requires standard local chat mode."));
            return;
        }

        if (!AutoCompactSettings.isStatus(arguments)) {
            try {
                if (!AutoCompactSettings.apply(config, arguments)) {
                    printAutoCompactUsage();
                    return;
                }
                config.saveLoadedOrGlobal();
                agenticLoop.refreshCompactionPolicy();
            } catch (Exception e) {
                ChatCompleter.printAbove(renderer.red(
                        "  Could not update auto-compaction: " + e.getMessage()));
                printAutoCompactUsage();
                return;
            }
        } else {
            agenticLoop.refreshCompactionPolicy();
        }
        printAutoCompactStatus(config);
    }

    private void printAutoCompactStatus(ChatConfig config) {
        if (agenticLoop.claudeCodeCompactsSession()) {
            ChatCompleter.printAbove(renderer.cyan("  Auto-compaction: Claude Code managed"));
            ChatCompleter.printAbove(renderer.dim("  " + agenticLoop.claudeCompactionPolicyDescription()));
            ChatCompleter.printAbove(renderer.dim(String.format(Locale.ROOT,
                    "  working context budget: %,d tokens (not an exact compaction trigger)",
                    agenticLoop.contextWindowTokens())));
            ChatCompleter.printAbove(renderer.dim("  Kompile on/off/threshold/context/output/reserve settings do not configure claude -p."));
            return;
        }
        String state = agenticLoop.autoCompactEnabled() ? "enabled" : "disabled";
        ChatCompleter.printAbove(renderer.cyan("  Auto-compaction: ") + state);
        ChatCompleter.printAbove(renderer.dim("  strategy: "
                + agenticLoop.compactionStrategyDescription()));
        ChatCompleter.printAbove(renderer.dim(String.format(Locale.ROOT,
                "  active model limits: %,d context / %,d output tokens",
                agenticLoop.contextWindowTokens(), agenticLoop.maxOutputTokens())));
        ChatCompleter.printAbove(renderer.dim(String.format(Locale.ROOT,
                "  trigger: %,d tokens (%.0f%% ceiling, %,d reserved)",
                agenticLoop.compactionTriggerTokens(),
                agenticLoop.autoCompactThreshold() * 100.0d,
                agenticLoop.compactionReserveTokens())));
        ChatCompleter.printAbove(renderer.dim("  overrides: context="
                + tokenSetting(config.getContextWindowTokens()) + ", output="
                + tokenSetting(config.getMaxOutputTokens()) + ", reserve="
                + tokenSetting(config.getCompactionReserveTokens()) + ", local-mode="
                + config.getLocalCompactionMode()));
    }

    private void handleLocalRuntime(String arguments) {
        ChatConfig config = repl.getChatConfig();
        Path home = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        ai.kompile.cli.main.models.LocalRuntimeSettings.Outcome outcome =
                ai.kompile.cli.main.models.LocalRuntimeSettings.execute(home, config, arguments, true);
        if (outcome.changed() && agenticLoop != null) {
            agenticLoop.invalidateLocalContextCache();
            agenticLoop.refreshCompactionPolicy();
        }
        String text = outcome.message();
        for (String line : text.split("\n", -1)) {
            ChatCompleter.printAbove(outcome.ok() ? renderer.dim("  " + line) : renderer.red("  " + line));
        }
    }

    private String tokenSetting(int value) {
        return AutoCompactSettings.tokens(value);
    }

    private void printAutoCompactUsage() {
        AutoCompactSettings.USAGE.lines().forEach(line -> ChatCompleter.printAbove(renderer.dim("  " + line)));
    }

    // ========================================================================
    // RAG toggle
    // ========================================================================

    private void toggleRag(String arg) {
        String trimmed = arg.trim();
        if ("on".equalsIgnoreCase(trimmed)) {
            repl.setRagEnabled(true);
            updateSessionRag(true);
            chatHistory.logSystem("RAG enabled.");
            System.out.println("RAG enabled.");
        } else if ("off".equalsIgnoreCase(trimmed)) {
            repl.setRagEnabled(false);
            updateSessionRag(false);
            chatHistory.logSystem("RAG disabled.");
            System.out.println("RAG disabled.");
        } else {
            System.out.println("RAG is currently " + (repl.isRagEnabled() ? "enabled" : "disabled") + ".");
            System.out.println("Usage: /rag on|off");
        }
    }

    private String serverSystemPrompt(String customPrompt) {
        if (customPrompt != null) {
            serverCustomSystemPrompt = customPrompt.isBlank() ? null : customPrompt.strip();
        }
        String projectPrompt = agenticLoop.getProjectContextPrompt();
        String base = serverCustomSystemPrompt == null
                ? "You are a helpful AI assistant." : serverCustomSystemPrompt;
        return projectPrompt.isBlank() ? base : base + "\n\n" + projectPrompt;
    }

    private void updateSessionRag(boolean enabled) {
        try {
            ObjectNode args = objectMapper.createObjectNode();
            args.put("sessionId", sessionId);
            args.put("agentName", repl.getAgentName());
            args.put("enableRag", enabled);
            args.put("semanticK", 5);
            args.put("keywordK", 5);
            args.put("similarityThreshold", 0.5);
            args.put("systemPrompt", serverSystemPrompt(null));
            mcpClient.callTool("update_session_config", args);
        } catch (Exception e) {
            // Best effort
        }
    }

    // ========================================================================
    // Server agents
    // ========================================================================

    private void listAgents() {
        try {
            String rawResult = mcpClient.callTool("list_agents", (JsonNode) null);
            try {
                com.fasterxml.jackson.databind.JsonNode json = objectMapper.readTree(rawResult);
                com.fasterxml.jackson.databind.JsonNode agents = json.path("agents");
                if (!agents.isArray() || agents.isEmpty()) {
                    System.out.println("No server agents available.");
                    return;
                }
                System.out.println("Available server agents:");
                for (com.fasterxml.jackson.databind.JsonNode agent : agents) {
                    String name = agent.path("name").asText();
                    boolean available = agent.path("available").asBoolean(false);
                    boolean isDefault = agent.path("isDefault").asBoolean(false);
                    String status = available ? "available" : "unavailable";
                    String marker = isDefault ? " (default)" : "";
                    String active = name.equals(repl.getAgentName()) ? " *" : "";
                    System.out.printf("  %-20s [%s]%s%s%n", name, status, marker, active);
                }
            } catch (Exception e) {
                System.out.println(rawResult);
            }
        } catch (Exception e) {
            System.err.println("Error listing agents: " + e.getMessage());
        }
    }

    private void switchAgent(String name) {
        if (name.isBlank()) {
            System.out.println("Current server agent: " + repl.getAgentName());
            System.out.println("Usage: /agent <name> (see /agents for available agents)");
            return;
        }

        String newAgent = name.trim();
        try {
            ObjectNode args = objectMapper.createObjectNode();
            args.put("sessionId", sessionId);
            args.put("agentName", newAgent);
            args.put("enableRag", repl.isRagEnabled());
            args.put("semanticK", 5);
            args.put("keywordK", 5);
            args.put("similarityThreshold", 0.5);
            args.put("systemPrompt", serverSystemPrompt(null));
            String rawResult = mcpClient.callTool("update_session_config", args);

            com.fasterxml.jackson.databind.JsonNode json = objectMapper.readTree(rawResult);
            if ("error".equals(json.path("status").asText())) {
                System.err.println("Error: " + json.path("error").asText());
                return;
            }

            repl.setAgentName(newAgent);
            chatHistory.logSystem("Switched to server agent: " + repl.getAgentName());
            System.out.println("Switched to server agent: " + repl.getAgentName());
        } catch (Exception e) {
            System.err.println("Error switching agent: " + e.getMessage());
        }
    }

    // ========================================================================
    // Config
    // ========================================================================

    private void handleConfig(String rest) {
        if (rest.isBlank()) {
            showConfig();
            return;
        }

        String[] parts = rest.trim().split("\\s+", 2);
        if (parts.length < 2) {
            System.out.println("Usage: /config <key> <value>");
            System.out.println("Keys: semanticK, keywordK, similarityThreshold, systemPrompt");
            return;
        }

        String key = parts[0];
        String value = parts[1];

        try {
            ObjectNode args = objectMapper.createObjectNode();
            args.put("sessionId", sessionId);
            args.put("agentName", repl.getAgentName());
            args.put("enableRag", repl.isRagEnabled());
            args.put("semanticK", 5);
            args.put("keywordK", 5);
            args.put("similarityThreshold", 0.5);
            args.put("systemPrompt", serverSystemPrompt(null));

            switch (key.toLowerCase()) {
                case "semantick":
                    args.put("semanticK", Integer.parseInt(value));
                    break;
                case "keywordk":
                    args.put("keywordK", Integer.parseInt(value));
                    break;
                case "similaritythreshold":
                    args.put("similarityThreshold", Double.parseDouble(value));
                    break;
                case "systemprompt":
                    args.put("systemPrompt", serverSystemPrompt(value));
                    break;
                default:
                    System.out.println("Unknown config key: " + key);
                    System.out.println("Keys: semanticK, keywordK, similarityThreshold, systemPrompt");
                    return;
            }

            mcpClient.callTool("update_session_config", args);
            chatHistory.logSystem("Config updated: " + key + " = " + value);
            System.out.println("Updated " + key + " = " + value);
        } catch (NumberFormatException e) {
            System.err.println("Invalid value for " + key + ": " + value);
        } catch (Exception e) {
            System.err.println("Error updating config: " + e.getMessage());
        }
    }

    private void showConfig() {
        try {
            ObjectNode args = objectMapper.createObjectNode();
            args.put("sessionId", sessionId);
            String rawResult = mcpClient.callTool("get_session_config", args);

            try {
                com.fasterxml.jackson.databind.JsonNode json = objectMapper.readTree(rawResult);
                com.fasterxml.jackson.databind.JsonNode config = json.path("configuration");
                if (config.isMissingNode()) {
                    System.out.println(rawResult);
                    return;
                }

                System.out.println("Session configuration:");
                System.out.println("  Session ID:           " + config.path("sessionId").asText(""));
                System.out.println("  Server agent:         " + config.path("agentName").asText(""));
                System.out.println("  Local agent:          " + repl.getLocalAgentName());
                System.out.println("  RAG enabled:          " + config.path("enableRag").asBoolean(false));
                System.out.println("  Semantic K:           " + config.path("semanticK").asInt(0));
                System.out.println("  Keyword K:            " + config.path("keywordK").asInt(0));
                System.out.println("  Similarity threshold: " + config.path("similarityThreshold").asDouble(0));
                System.out.println("  Keyword search:       " + config.path("enableKeywordSearch").asBoolean(false));
                System.out.println("  Semantic search:      " + config.path("enableSemanticSearch").asBoolean(false));
                System.out.println("  Max history:          " + config.path("maxHistoryMessages").asInt(0));
                String prompt = config.path("systemPrompt").asText("");
                if (!prompt.isEmpty()) {
                    System.out.println("  System prompt:        " + truncate(prompt, 60));
                }

                int convSize = json.path("conversationSize").asInt(-1);
                if (convSize >= 0) {
                    System.out.println("  Conversation size:    " + convSize + " messages");
                }
            } catch (Exception e) {
                System.out.println(rawResult);
            }
        } catch (Exception e) {
            System.err.println("Error fetching config: " + e.getMessage());
        }
    }

    private void listSessions() {
        try {
            String rawResult = mcpClient.callTool("list_chat_sessions", (JsonNode) null);
            try {
                com.fasterxml.jackson.databind.JsonNode json = objectMapper.readTree(rawResult);
                com.fasterxml.jackson.databind.JsonNode sessions = json.path("sessions");
                int count = json.path("sessionCount").asInt(0);

                if (!sessions.isArray() || sessions.isEmpty()) {
                    System.out.println("No active server chat sessions.");
                    return;
                }

                System.out.println("Active server sessions (" + count + "):");
                for (com.fasterxml.jackson.databind.JsonNode session : sessions) {
                    String sid = session.path("sessionId").asText("");
                    String agent = session.path("agentName").asText("none");
                    boolean rag = session.path("enableRag").asBoolean(false);
                    int msgCount = session.path("messageCount").asInt(0);
                    String active = sid.equals(sessionId) ? " *" : "";
                    System.out.printf("  %-30s agent=%-10s rag=%-5s msgs=%d%s%n",
                            sid, agent, rag, msgCount, active);
                }
            } catch (Exception e) {
                System.out.println(rawResult);
            }
        } catch (Exception e) {
            System.err.println("Error listing sessions: " + e.getMessage());
        }
    }

    // ========================================================================
    // Memory
    // ========================================================================

    /**
     * /gc — garbage-collect Kompile home stores through the shared {@link GcTool}.
     * Subcommands: (none) report, run [targets...], chats, purge [--grace N],
     * memory [apply], pin/unpin/restore &lt;id&gt;. Any form that destroys data
     * requires an explicit apply/yes token; everything else is a dry run. --all-projects widens
     * report/run/purge/compress from the current project's .kompile to every known project's.
     */
    private void handleGc(String rest) {
        var tool = new GcTool(objectMapper);
        GcTool.Command parsed = GcTool.parseCommand(rest);
        if (!parsed.runs()) {
            boolean help = parsed.message().equals(GcTool.COMMAND_HELP);
            System.out.println(help ? parsed.message() : renderer.yellow("  " + parsed.message()));
            return;
        }
        ObjectNode params = parsed.params();
        if (parsed.dryRunNotice()) System.out.println(renderer.dim("  Dry run — add --yes to apply."));
        try {
            Path workDir = repl.getWorkingDirectory();
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService, workDir, toolRegistry);
            ToolResult result = tool.execute(params, context);
            String title = result.getTitle() == null || result.getTitle().isEmpty() ? "gc" : result.getTitle();
            System.out.println(result.isError() ? renderer.yellow("  " + title) : renderer.cyan("  " + title));
            System.out.println(result.getOutput() == null ? "" : result.getOutput());
        } catch (ToolExecutionException e) {
            System.out.println(renderer.yellow("  gc failed: " + e.getMessage()));
        }
    }

    /**
     * /blob-store — configure, sync, search, read, restore, or serve remote archive/transcript blob
     * stores through the shared {@link BlobStoreTool}. {@code /blob-store setup} runs an interactive
     * terminal wizard with masked secret input so credentials never enter chat transcripts.
     */
    private void handleExtension(String rest) {
        String trimmed = rest == null ? "" : rest.trim();
        if ("help".equalsIgnoreCase(trimmed) || "--help".equals(trimmed) || "-h".equals(trimmed)) {
            System.out.println("Usage: /extension [list | inspect <id> [--json] | install <dir|zip|https-url> [--replace] [--sha256 <hex>] | remove <id>]");
            return;
        }
        String[] args;
        if (trimmed.isEmpty() || "list".equalsIgnoreCase(trimmed)) {
            args = new String[0];
        } else {
            args = tokenizeShellLike(trimmed);
        }
        java.io.StringWriter outBuf = new java.io.StringWriter();
        java.io.StringWriter errBuf = new java.io.StringWriter();
        picocli.CommandLine cmd = new picocli.CommandLine(new ai.kompile.cli.main.extensions.ExtensionCommand());
        cmd.setOut(new java.io.PrintWriter(outBuf, true));
        cmd.setErr(new java.io.PrintWriter(errBuf, true));
        int rc = cmd.execute(args);
        String outText = outBuf.toString().trim();
        String errText = errBuf.toString().trim();
        if (!outText.isEmpty()) {
            System.out.println(outText);
        }
        if (!errText.isEmpty()) {
            System.out.println(renderer.yellow(errText));
        }
        if (rc != 0 && errText.isEmpty() && outText.isEmpty()) {
            System.out.println(renderer.yellow("  /extension exited with code " + rc));
        }
    }

    private static String[] tokenizeShellLike(String input) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens.toArray(String[]::new);
    }

    private void handleBlobStore(String rest) {
        var tool = new BlobStoreTool(objectMapper);
        BlobStoreTool.Command parsed = BlobStoreTool.parseCommand(rest);
        if (parsed.interactiveSetup()) {
            runBlobStoreSetupWizard(tool);
            return;
        }
        if (!parsed.runs()) {
            boolean help = BlobStoreTool.COMMAND_HELP.equals(parsed.message());
            System.out.println(help ? parsed.message() : renderer.yellow("  " + parsed.message()));
            return;
        }
        if (parsed.dryRunNotice()) {
            System.out.println(renderer.dim("  Dry run — add --yes to apply."));
        }
        try {
            Path workDir = repl.getWorkingDirectory();
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService, workDir, toolRegistry);
            ToolResult result = tool.execute(parsed.params(), context);
            String title = result.getTitle() == null || result.getTitle().isEmpty() ? "blob-store" : result.getTitle();
            System.out.println(result.isError() ? renderer.yellow("  " + title) : renderer.cyan("  " + title));
            System.out.println(result.getOutput() == null ? "" : result.getOutput());
        } catch (ToolExecutionException e) {
            System.out.println(renderer.yellow("  blob-store failed: " + e.getMessage()));
        }
    }

    private void handleSources(String rest) {
        var tool = new SourcesTool();
        SourcesTool.Command parsed = SourcesTool.parseCommand(rest);
        if (!parsed.runs()) {
            boolean help = SourcesTool.COMMAND_HELP.equals(parsed.message());
            System.out.println(help ? parsed.message() : renderer.yellow("  " + parsed.message()));
            return;
        }
        if (parsed.dryRunNotice()) {
            System.out.println(renderer.dim("  Dry run — add --yes to apply."));
        }
        try {
            Path workDir = repl.getWorkingDirectory();
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService, workDir, toolRegistry);
            ToolResult result = tool.execute(parsed.params(), context);
            String title = result.getTitle() == null || result.getTitle().isEmpty() ? "sources" : result.getTitle();
            System.out.println(result.isError() ? renderer.yellow("  " + title) : renderer.cyan("  " + title));
            System.out.println(result.getOutput() == null ? "" : result.getOutput());
        } catch (ToolExecutionException e) {
            System.out.println(renderer.yellow("  sources failed: " + e.getMessage()));
        }
    }

    private void handleMigrate(String rest) {
        String trimmed = rest == null ? "" : rest.trim();
        if (trimmed.isEmpty() || "wizard".equalsIgnoreCase(trimmed)
                || "--wizard".equals(trimmed) || "-w".equals(trimmed)) {
            if (repl.openMigrateWizard()) {
                return;
            }
            System.out.println(renderer.yellow("  Interactive /migrate wizard requires a terminal reader. Use CLI parameters:"));
            System.out.println("  /migrate --list-peers");
            System.out.println("  /migrate --from <peer|local> --to <peer|local> [--components memories,transcripts,skills,roles] [--dry-run] [--yes]");
            return;
        }
        String[] args = tokenizeShellLike(trimmed);
        java.io.StringWriter outBuf = new java.io.StringWriter();
        java.io.StringWriter errBuf = new java.io.StringWriter();
        picocli.CommandLine cmd = new picocli.CommandLine(
                new ai.kompile.cli.main.sync.MigrateCommand(repl.getWorkingDirectory()));
        cmd.setOut(new java.io.PrintWriter(outBuf, true));
        cmd.setErr(new java.io.PrintWriter(errBuf, true));
        int rc = cmd.execute(args);
        String outText = outBuf.toString().trim();
        String errText = errBuf.toString().trim();
        if (!outText.isEmpty()) {
            System.out.println(outText);
        }
        if (!errText.isEmpty()) {
            System.out.println(renderer.yellow(errText));
        }
        if (rc != 0 && errText.isEmpty() && outText.isEmpty()) {
            System.out.println(renderer.yellow("  /migrate exited with code " + rc));
        }
    }

    private void handleIntegrations(String rest) {
        IntegrationsTool.Command parsed = IntegrationsTool.parseCommand(rest);
        if (parsed.interactiveAuth()) {
            runInteractiveIntegrationAuth(parsed.interactiveAction(), parsed.interactiveTarget());
            return;
        }
        if (!parsed.runs()) {
            boolean help = IntegrationsTool.COMMAND_HELP.equals(parsed.message());
            System.out.println(help ? parsed.message() : renderer.yellow("  " + parsed.message()));
            return;
        }
        try {
            var tool = new IntegrationsTool();
            Path workDir = repl.getWorkingDirectory();
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService, workDir, toolRegistry);
            ToolResult result = tool.execute(parsed.params(), context);
            String title = result.getTitle() == null || result.getTitle().isEmpty() ? "integrations" : result.getTitle();
            System.out.println(result.isError() ? renderer.yellow("  " + title) : renderer.cyan("  " + title));
            System.out.println(result.getOutput() == null ? "" : result.getOutput());
        } catch (ToolExecutionException e) {
            System.out.println(renderer.yellow("  integrations failed: " + e.getMessage()));
        }
    }

    private void runInteractiveIntegrationAuth(String action, String target) {
        Console console = System.console();
        BufferedReader fallback = console == null ? new BufferedReader(new InputStreamReader(System.in)) : null;
        try {
            switch (action) {
                case "client" -> {
                    String provider = target.trim().toLowerCase(Locale.ROOT);
                    AuthCommand.LoginCommand.ClientRequirement req =
                            AuthCommand.LoginCommand.ClientRequirement.forProvider(provider);
                    if (req == AuthCommand.LoginCommand.ClientRequirement.NONE) {
                        System.out.println(renderer.yellow("  Provider '" + provider
                                + "' does not use an OAuth client registration."));
                        return;
                    }
                    System.out.println(renderer.cyan("  OAuth App Registration for " + provider));
                    if (!req.setupHint().isBlank()) {
                        System.out.println(renderer.dim("  " + req.setupHint()));
                    }
                    String redirectUri = AuthCommand.LoginCommand.ClientRequirement.redirectUriFor(provider);
                    if (redirectUri != null) {
                        System.out.println(renderer.dim("  Redirect URI: " + redirectUri));
                    }
                    String clientId = req.clientId() ? promptLine(console, fallback, "  Client ID: ", "") : null;
                    String clientSecret = req.clientSecret() ? promptSecret(console, fallback, "  Client Secret: ") : null;
                    String tenantId = req.tenantId() ? promptLine(console, fallback, "  Tenant ID [common]: ", "") : null;
                    if ((clientId == null || clientId.isBlank()) && (clientSecret == null || clientSecret.isBlank())) {
                        System.out.println(renderer.yellow("  Cancelled — nothing saved."));
                        return;
                    }
                    OAuthClientSettings settings = OAuthClientSettings.create();
                    settings.put(provider, new OAuthClientSettings.ClientCredentials(
                            clientId == null || clientId.isBlank() ? null : clientId.trim(),
                            clientSecret == null || clientSecret.isBlank() ? null : clientSecret.trim(),
                            tenantId == null || tenantId.isBlank() ? null : tenantId.trim()));
                    System.out.println(renderer.cyan("  Saved OAuth app registration for " + provider
                            + " to " + settings.getSettingsPath()));
                }
                case "login" -> {
                    String provider = target.trim().toLowerCase(Locale.ROOT);
                    OAuthProviderRegistry registry = new OAuthProviderRegistry();
                    if (registry.find(provider).isEmpty()) {
                        System.out.println(renderer.yellow("  No built-in OAuth flow for '" + provider
                                + "'. Use /integrations token " + provider + " for static tokens."));
                        return;
                    }
                    OAuthProviderFlow.Interaction interaction = new OAuthProviderFlow.Interaction() {
                        @Override
                        public void info(String message) {
                            System.out.println(renderer.dim("  " + message));
                        }

                        @Override
                        public void authorizationUrl(URI url, String instructions) {
                            if (instructions != null && !instructions.isBlank()) {
                                System.out.println(renderer.cyan("  " + instructions));
                            }
                            System.out.println("  Open: " + url);
                        }

                        @Override
                        public void deviceCode(String userCode, URI verificationUri,
                                               Integer intervalSeconds, Integer expiresInSeconds) {
                            System.out.println(renderer.cyan("  Open: " + verificationUri));
                            System.out.println(renderer.cyan("  Code: " + userCode));
                        }

                        @Override
                        public String prompt(String message) throws IOException {
                            return promptLine(console, fallback, "  " + message, "");
                        }

                        @Override
                        public String secret(String message) throws IOException {
                            return promptSecret(console, fallback, "  " + message);
                        }
                    };
                    AuthCommand.LoginCommand.ClientRequirement req =
                            AuthCommand.LoginCommand.ClientRequirement.forProvider(provider);
                    OAuthClientSettings clientSettings = OAuthClientSettings.create();
                    if (req != AuthCommand.LoginCommand.ClientRequirement.NONE
                            && !req.satisfied(provider, clientSettings)) {
                        runInteractiveIntegrationAuth("client", provider);
                    }
                    CredentialStore store = CredentialStore.create();
                    OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
                    ManagedCredential cred = manager.login(
                            provider, null, true,
                            new OAuthProviderFlow.LoginOptions(null, false, null, null),
                            interaction);
                    String savedName = store.credentialName(provider, cred);
                    store.switchCredential(provider, savedName, true);
                    System.out.println(renderer.cyan("  Signed in to " + provider + " as '" + savedName + "' (active)."));
                }
                case "token" -> {
                    String provider = target.trim().toLowerCase(Locale.ROOT);
                    String label = promptLine(console, fallback, "  Credential label [default]: ", "default");
                    String secret = promptSecret(console, fallback, "  Token / app password for " + provider + ": ");
                    if (secret == null || secret.isBlank()) {
                        System.out.println(renderer.yellow("  Cancelled — empty token."));
                        return;
                    }
                    CredentialStore.create().putApiKey(provider, label, secret.trim(), true);
                    System.out.println(renderer.cyan("  Saved local credential '" + label + "' for " + provider + " (active)."));
                }
                case "obsidian-token" -> {
                    String vaultName = target.trim();
                    String token = promptSecret(console, fallback, "  Obsidian Local REST API token for '" + vaultName + "': ");
                    if (token == null || token.isBlank()) {
                        System.out.println(renderer.yellow("  Cancelled — empty token."));
                        return;
                    }
                    CredentialStore.create().putApiKey(ObsidianVaultRegistry.REST_TOKEN_PROVIDER, vaultName, token.trim(), false);
                    System.out.println(renderer.cyan("  Saved Obsidian REST API token for vault '" + vaultName + "'."));
                }
                case "erp" -> {
                    System.out.println(renderer.cyan("  ERP Connection Setup (stored locally in CredentialStore)"));
                    System.out.println(renderer.dim("  Types: "
                            + String.join(", ", ErpSourceConfiguration.TYPES.stream().sorted().toList())));
                    String type = promptLine(console, fallback, "  Source type: ", "").toUpperCase(Locale.ROOT);
                    String name = promptLine(console, fallback, "  Connection name: ", target == null ? "" : target);
                    String root = promptLine(console, fallback, "  HTTPS service root: ", "");
                    String tenant = promptLine(console, fallback, "  Tenant (optional; required for INFOR_MONGOOSE): ", "");
                    String username = promptLine(console, fallback, "  Basic username (blank for bearer token): ", "");
                    String secret = promptSecret(console, fallback, "  Password or bearer token: ");
                    ErpConnectionCredentials.save(CredentialStore.create(), type, name, root, tenant, username, secret, 0L);
                    System.out.println(renderer.cyan("  Saved ERP connection '" + name + "' (" + type
                            + "). Use properties.connectionName in crawl_documents."));
                }
                default -> System.out.println(renderer.yellow("  Unsupported interactive integration action: " + action));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            System.out.println(renderer.yellow("  Integration sign-in interrupted."));
        } catch (Exception e) {
            System.out.println(renderer.yellow("  Integration setup failed: " + e.getMessage()));
        }
    }

    private void runBlobStoreSetupWizard(BlobStoreTool tool) {
        Console console = System.console();
        BufferedReader fallback = console == null ? new BufferedReader(new InputStreamReader(System.in)) : null;
        try {
            System.out.println(renderer.cyan("  Kompile Blob Store Setup (secrets are masked and stored in ~/.kompile/auth.json)"));
            String name = promptLine(console, fallback, "  Store name [default]: ", "default");
            String provider = promptLine(console, fallback, "  Provider (s3 | filesystem | kompile-http) [s3]: ", "s3")
                    .toLowerCase(Locale.ROOT);

            ObjectNode params = objectMapper.createObjectNode();
            params.put("action", "configure");
            params.put("name", name);
            params.put("provider", provider);

            switch (provider) {
                case "s3" -> {
                    String bucket = promptLine(console, fallback, "  Bucket name: ", "");
                    String endpoint = promptLine(console, fallback, "  Endpoint URL (blank for AWS S3): ", "");
                    String region = promptLine(console, fallback, "  Region [us-east-1]: ", "us-east-1");
                    String prefix = promptLine(console, fallback, "  Key prefix [kompile/]: ", "kompile/");
                    String pathStyle = promptLine(console, fallback, "  Path-style URLs? (y/n) [y]: ", "y");
                    String accessKey = promptLine(console, fallback, "  Access key ID (blank to use env): ", "");
                    String secretKey = promptSecret(console, fallback, "  Secret access key (blank to use env): ");
                    params.put("bucket", bucket);
                    if (!endpoint.isEmpty()) params.put("endpoint", endpoint);
                    params.put("region", region);
                    params.put("prefix", prefix);
                    params.put("path_style", !pathStyle.toLowerCase(Locale.ROOT).startsWith("n"));
                    if (!accessKey.isEmpty()) params.put("access_key", accessKey);
                    if (!secretKey.isEmpty()) params.put("secret_key", secretKey);
                }
                case "filesystem" -> {
                    String localPath = promptLine(console, fallback, "  Directory path: ", "");
                    params.put("local_path", localPath);
                }
                case "kompile-http" -> {
                    String endpoint = promptLine(console, fallback, "  Remote harness URL (e.g. https://host:8443): ", "");
                    String fingerprint = promptLine(console, fallback, "  TLS SHA-256 fingerprint (64 hex chars): ", "");
                    String secretFile = promptLine(console, fallback, "  Token file path (blank to paste token): ", "");
                    params.put("endpoint", endpoint);
                    if (!fingerprint.isEmpty()) params.put("fingerprint", fingerprint);
                    if (!secretFile.isEmpty()) {
                        params.put("secret_file", secretFile);
                    } else {
                        String token = promptSecret(console, fallback, "  Bearer token: ");
                        if (!token.isEmpty()) params.put("token", token);
                    }
                    String ro = promptLine(console, fallback, "  Read-only? (y/n) [y]: ", "y");
                    params.put("read_only", !ro.toLowerCase(Locale.ROOT).startsWith("n"));
                }
                default -> {
                    System.out.println(renderer.yellow("  Unsupported provider: " + provider));
                    return;
                }
            }

            Path workDir = repl.getWorkingDirectory();
            ToolContext context = new ToolContext(sessionId, chatAgent(), permissionService, workDir, toolRegistry);
            ToolResult saved = tool.execute(params, context);
            System.out.println(saved.isError() ? renderer.yellow("  " + saved.getOutput()) : saved.getOutput());
            if (!saved.isError()) {
                String runTest = promptLine(console, fallback, "  Test connectivity now? (y/n) [y]: ", "y");
                if (!runTest.toLowerCase(Locale.ROOT).startsWith("n")) {
                    ObjectNode testParams = objectMapper.createObjectNode();
                    testParams.put("action", "test");
                    testParams.put("name", name);
                    ToolResult tested = tool.execute(testParams, context);
                    System.out.println(tested.isError() ? renderer.yellow("  " + tested.getOutput()) : tested.getOutput());
                }
            }
        } catch (IOException | ToolExecutionException e) {
            System.out.println(renderer.yellow("  blob-store setup failed: " + e.getMessage()));
        }
    }

    private static String promptLine(Console console, BufferedReader fallback, String prompt, String defaultVal)
            throws IOException {
        String raw;
        if (console != null) {
            raw = console.readLine(prompt);
        } else {
            System.out.print(prompt);
            System.out.flush();
            raw = fallback.readLine();
        }
        String trimmed = raw == null ? "" : raw.trim();
        return trimmed.isEmpty() ? defaultVal : trimmed;
    }

    private static String promptSecret(Console console, BufferedReader fallback, String prompt) throws IOException {
        if (console != null) {
            char[] chars = console.readPassword(prompt);
            if (chars == null) return "";
            String value = new String(chars).trim();
            Arrays.fill(chars, '\0');
            return value;
        }
        return promptLine(null, fallback, prompt, "");
    }



    private void handleMemory(String rest) {
        ChatMemory chatMemory = repl.getChatMemory();
        if (chatMemory == null) return;

        String trimmed = rest.trim().toLowerCase();

        if (trimmed.isEmpty()) {
            System.out.println(chatMemory.getStatus());
            return;
        }

        switch (trimmed) {
            case "on":
                chatMemory.setEnabled(true);
                chatHistory.logSystem("Memory enabled.");
                System.out.println("Memory enabled.");
                break;

            case "off":
                chatMemory.setEnabled(false);
                chatHistory.logSystem("Memory disabled.");
                System.out.println("Memory disabled.");
                break;

            case "persistent on":
                chatMemory.setPersistentMemoryEnabled(true);
                chatMemory.reloadPersistentMemory();
                chatHistory.logSystem("Persistent memory (MEMORY.md) enabled.");
                System.out.println("Persistent memory enabled. MEMORY.md files will be loaded.");
                break;

            case "persistent off":
                chatMemory.setPersistentMemoryEnabled(false);
                chatHistory.logSystem("Persistent memory (MEMORY.md) disabled.");
                System.out.println("Persistent memory disabled.");
                break;

            case "transcripts on":
                chatMemory.setTranscriptSearchEnabled(true);
                chatHistory.logSystem("Transcript memory search enabled.");
                System.out.println("Transcript search enabled.");
                break;

            case "transcripts off":
                chatMemory.setTranscriptSearchEnabled(false);
                chatHistory.logSystem("Transcript memory search disabled.");
                System.out.println("Transcript search disabled.");
                break;

            case "rag on":
                chatMemory.setRagSearchEnabled(true);
                chatHistory.logSystem("RAG memory search enabled.");
                System.out.println("RAG memory search enabled.");
                break;

            case "rag off":
                chatMemory.setRagSearchEnabled(false);
                chatHistory.logSystem("RAG memory search disabled.");
                System.out.println("RAG memory search disabled.");
                break;

            case "reload":
                chatMemory.reloadPersistentMemory();
                System.out.println("Persistent memory reloaded from MEMORY.md files.");
                break;

            case "show":
                String content = chatMemory.getPersistentMemoryContent();
                if (content != null && !content.isBlank()) {
                    System.out.println(content);
                } else {
                    System.out.println("No MEMORY.md files found.");
                    System.out.println("Create one at .kompile/memory/MEMORY.md (project) or ~/.kompile/memory/MEMORY.md (global).");
                }
                break;

            default:
                if (trimmed.startsWith("search ")) {
                    String query = rest.trim().substring(7).trim();
                    if (query.isEmpty()) {
                        System.out.println("Usage: /memory search <query>");
                        return;
                    }
                    System.out.println(chatMemory.search(query));
                } else if (trimmed.equals("compact") || trimmed.startsWith("compact ")) {
                    compactMemory(trimmed.substring("compact".length()), chatMemory);
                } else if (trimmed.equals("stats") || trimmed.startsWith("stats ")) {
                    runMemoryMaintenanceAction("stats", trimmed.substring("stats".length()), chatMemory);
                } else if (trimmed.equals("prune") || trimmed.startsWith("prune ")) {
                    runMemoryMaintenanceAction("prune", trimmed.substring("prune".length()), chatMemory);
                } else if (trimmed.equals("sync") || trimmed.startsWith("sync ")) {
                    runMemoryMaintenanceAction("sync_index", trimmed.substring("sync".length()), chatMemory);
                } else {
                    System.out.println("Usage:");
                    System.out.println("  /memory                 Show memory status");
                    System.out.println("  /memory on|off          Toggle all memory");
                    System.out.println("  /memory persistent on|off  Toggle MEMORY.md loading");
                    System.out.println("  /memory transcripts on|off Toggle transcript search");
                    System.out.println("  /memory rag on|off      Toggle RAG search");
                    System.out.println("  /memory show            Show loaded MEMORY.md content");
                    System.out.println("  /memory reload          Reload MEMORY.md from disk");
                    System.out.println("  /memory search <query>  Search all memory sources");
                    System.out.println("  /memory stats [global]  Show active/scoped/stale usage stats");
                    System.out.println("  /memory prune [global] [days=60] [apply]  Archive stale unused project memories (dry run unless apply)");
                    System.out.println("  /memory sync [global]   Reconcile MEMORY.md index with active files on disk");
                    System.out.println("  /memory compact [global] [apply]  Collapse duplicate memories (dry run unless apply)");
                }
                break;
        }
    }

    private void runMemoryMaintenanceAction(String action, String args, ChatMemory chatMemory) {
        String[] parts = args == null || args.isBlank() ? new String[0] : args.trim().split("\\s+");
        String scope = "project";
        boolean apply = false;
        int staleDays = 60;
        for (String p : parts) {
            String lower = p.toLowerCase(Locale.ROOT);
            if ("global".equals(lower)) scope = "global";
            else if ("apply".equals(lower) || "--apply".equals(lower)) apply = true;
            else if (lower.startsWith("days=")) {
                try { staleDays = Math.max(1, Integer.parseInt(lower.substring(5))); } catch (NumberFormatException ignored) {}
            } else if (lower.matches("[0-9]+")) {
                try { staleDays = Math.max(1, Integer.parseInt(lower)); } catch (NumberFormatException ignored) {}
            }
        }
        try {
            var params = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode();
            params.put("action", action);
            params.put("scope", scope);
            if ("prune".equals(action)) {
                params.put("apply", apply);
                params.put("stale_days", staleDays);
            }
            var perms = new ai.kompile.cli.main.chat.permission.PermissionService();
            perms.setAutoApproveAll(true);
            var ctx = new ai.kompile.cli.main.chat.tools.ToolContext(
                    repl.getSessionId(), null, perms, workingDirectoryOrDot(), null);
            var result = new MemoryTool().execute(params, ctx);
            System.out.println(result.getOutput());
            if (!result.isError() && ("sync_index".equals(action) || ("prune".equals(action) && apply))) {
                chatMemory.reloadPersistentMemory();
            }
        } catch (Exception e) {
            System.out.println("Memory " + action + " failed: " + e.getMessage());
        }
    }

    /** {@code /memory compact [global] [apply]}: the memory tool's compact action, from the REPL. */
    private void compactMemory(String args, ChatMemory chatMemory) {
        Set<String> words = new HashSet<>(Arrays.asList(args.trim().split("\\s+")));
        String scope = words.contains("global") ? "global" : "project";
        boolean apply = words.contains("apply") || words.contains("--apply");
        Path memoryDir = MemoryTool.memoryDirectory(scope, workingDirectoryOrDot());
        try {
            MemoryCompactor.Plan plan = apply ? MemoryCompactor.apply(memoryDir) : MemoryCompactor.plan(memoryDir);
            System.out.println(plan.render(apply));
            if (apply && !plan.isEmpty()) {
                chatMemory.reloadPersistentMemory();
                chatHistory.logSystem("Compacted " + scope + " memory: " + plan.filesRemoved()
                        + " duplicate(s) collapsed into " + plan.groups().size() + " memories.");
            }
        } catch (IOException e) {
            System.out.println("Memory compaction failed: " + e.getMessage());
        }
    }

    private void handleRecall(String rest) {
        ChatMemory chatMemory = repl.getChatMemory();
        if (chatMemory == null) return;

        if (rest.isBlank()) {
            System.out.println("Usage: /recall <query>");
            System.out.println("Search across MEMORY.md, previous conversations, and RAG documents.");
            return;
        }

        System.out.println(chatMemory.search(rest.trim()));
    }

    // ========================================================================
    // Background tasks
    // ========================================================================

    private void listBackgroundTasks() {
        StringBuilder body = new StringBuilder();

        // Active tasks section
        List<BackgroundTaskManager.BackgroundTask> active = backgroundTaskManager.getActiveTasks();
        if (!active.isEmpty()) {
            body.append(renderer.bold(renderer.cyan("Active"))).append("\n");
            for (BackgroundTaskManager.BackgroundTask task : active) {
                body.append("  ").append(task.getStatusIcon())
                    .append(" [").append(renderer.cyan(task.getId())).append("] ")
                    .append(task.getDescription())
                    .append(renderer.dim(" (" + task.getElapsedTime() + ")"))
                    .append("\n");
            }
        }

        // Completed/failed tasks section
        List<BackgroundTaskManager.BackgroundTask> completed = backgroundTaskManager.getCompletedTasks();
        if (!completed.isEmpty()) {
            if (!active.isEmpty()) body.append("\n");
            body.append(renderer.bold(renderer.cyan("Recent"))).append("\n");
            int start = Math.max(0, completed.size() - 8);
            for (int i = start; i < completed.size(); i++) {
                BackgroundTaskManager.BackgroundTask task = completed.get(i);
                String icon = task.getStatus() == BackgroundTaskManager.BackgroundTask.BackgroundTaskStatus.COMPLETED
                        ? renderer.green(task.getStatusIcon()) : renderer.red(task.getStatusIcon());
                body.append("  ").append(icon)
                    .append(" [").append(renderer.dim(task.getId())).append("] ")
                    .append(task.getDescription())
                    .append(renderer.dim(" (" + task.getElapsedTime() + ")"));
                if (task.getError() != null) {
                    body.append(renderer.red(" — " + task.getError().getMessage()));
                }
                body.append("\n");
                // Output preview for completed tasks
                if (task.getStatus() == BackgroundTaskManager.BackgroundTask.BackgroundTaskStatus.COMPLETED
                        && task.getOutput() != null && !task.getOutput().isEmpty()) {
                    String preview = task.getOutput().replaceAll("\\s+", " ").trim();
                    if (preview.length() > 70) preview = preview.substring(0, 67) + "...";
                    body.append(renderer.dim("       " + preview)).append("\n");
                }
            }
        }

        if (active.isEmpty() && completed.isEmpty()) {
            body.append(renderer.dim("  No background tasks")).append("\n");
        }

        // Queue section
        MessageQueue messageQueue = queueManager.getMessageQueue();
        if (!messageQueue.isEmpty()) {
            body.append("\n");
            body.append(renderer.bold(renderer.cyan("Queue"))).append(renderer.dim(" (" + messageQueue.size() + " pending)")).append("\n");
            List<MessageQueue.QueuedMessage> messages = messageQueue.getAll();
            for (int i = 0; i < Math.min(messages.size(), 5); i++) {
                MessageQueue.QueuedMessage msg = messages.get(i);
                String prefix = i == 0 ? renderer.yellow("  → ") : renderer.dim("  " + (i + 1) + ". ");
                body.append(prefix).append(truncate(msg.getContent(), 60)).append("\n");
            }
            if (messages.size() > 5) {
                body.append(renderer.dim("  ... and " + (messages.size() - 5) + " more")).append("\n");
            }
            body.append("\n");
            if (queueManager.isAutoDequeueEnabled()) {
                body.append(renderer.green("  ✓ Auto-dequeue ON")).append(renderer.dim(" — messages send automatically")).append("\n");
            } else {
                body.append(renderer.yellow("  ○ Auto-dequeue OFF")).append(renderer.dim(" — use /queue-send to send manually")).append("\n");
            }
        }

        // Queue chain progress
        if (backgroundTaskManager.isInQueueChain()) {
            body.append(renderer.dim("  Processing " + backgroundTaskManager.getQueueChainCurrent()
                    + "/" + backgroundTaskManager.getQueueChainTotal())).append("\n");
        }

        System.out.println(ascii.panel("Jobs & Queue", body.toString(), AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();
        System.out.println(renderer.dim("  Escape              Cancel main operation; subagents keep running"));
        System.out.println(renderer.dim("  Ctrl+B              Background active subagent invocation"));
        System.out.println(renderer.dim("  Ctrl+X P            Toggle planning mode"));
        System.out.println(renderer.dim("  Ctrl+X T            Show todos"));
        System.out.println(renderer.dim("  Ctrl+X A            Cycle agent"));
        System.out.println(renderer.dim("  /jobs-remove <id>   Remove a completed task"));
        System.out.println(renderer.dim("  /jobs-clear         Clear all completed tasks"));
        System.out.println(renderer.dim("  /auto-dequeue       Toggle auto-send queued messages"));
        System.out.println();
    }

    private void removeBackgroundTask(String id) {
        if (id.isBlank()) {
            System.out.println("Usage: /jobs-remove <id>");
            return;
        }

        if (backgroundTaskManager.removeTask(id)) {
            System.out.println(renderer.green("Removed task [") + id + renderer.green("]"));
        } else {
            System.out.println(renderer.red("Task not found or still running: ") + id);
        }
    }

    private void clearCompletedBackgroundTasks() {
        backgroundTaskManager.clearCompletedTasks();
        System.out.println(renderer.green("Cleared completed tasks"));
    }

    // ========================================================================
    // Process management
    // ========================================================================

    private void showProcessPanel() {
        String body = statusBar.renderProcessPanel();
        System.out.println(ascii.panel("Processes & Subagents", body, AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();
        System.out.println(renderer.dim("  /process-kill <id>     Kill a running process"));
        System.out.println(renderer.dim("  /process-output <id>   View process output (last 30 lines)"));
        System.out.println(renderer.dim("  /process-logs [scope]  Browse, tail, page, search, or grep process logs"));
        System.out.println(renderer.dim("  /process-status <id>   Show process or watcher status"));
        System.out.println(renderer.dim("  /jobs                  View LLM background tasks & queue"));
        System.out.println(renderer.dim("  /statusbar             Toggle the status bar on/off"));
        System.out.println();
    }

    private void killProcess(String id) {
        if (id.isBlank()) {
            System.out.println("Usage: /process-kill <id>");
            return;
        }
        if (processManager.kill(id)) {
            System.out.println(renderer.green("Killed process [") + id + renderer.green("]"));
        } else {
            System.out.println(renderer.red("Process not found or not running: ") + id);
        }
    }

    /** Lists armed completion monitors, or cancels one: the process keeps running without waking the agent. */
    private void processMonitors(String args) {
        String[] words = args.isBlank() ? new String[0] : args.split("\\s+");
        if (words.length == 2 && words[0].equalsIgnoreCase("cancel")) {
            if (processManager.removeMonitor(words[1])) {
                System.out.println(renderer.green("Cancelled the completion monitor for [") + words[1] + renderer.green("]"));
            } else {
                System.out.println(renderer.red("No active monitor for process: ") + words[1]);
            }
            return;
        }
        if (words.length > 1 || (words.length == 1 && !words[0].equalsIgnoreCase("list"))) {
            System.out.println("Usage: /process-monitors [list | cancel <id>]");
            return;
        }
        List<BackgroundProcessManager.ProcessMonitor> monitors = processManager.listMonitors();
        StringBuilder body = new StringBuilder();
        for (BackgroundProcessManager.ProcessMonitor monitor : monitors) {
            BackgroundProcessManager.ProcessEntry entry = processManager.get(monitor.processId());
            body.append("[").append(monitor.processId()).append("]");
            if (entry != null) body.append(" ").append(entry.getState()).append(" · ").append(entry.getDescription());
            body.append(" · armed ").append(ProcessManagementTool.formatDuration(
                    java.time.Duration.between(monitor.createdAt(), java.time.Instant.now()))).append(" ago\n");
            if (!monitor.message().isBlank()) body.append("  -> ").append(monitor.message()).append("\n");
        }
        if (monitors.isEmpty()) body.append("No active process monitors\n");
        System.out.println(ascii.panel("Process Monitors", body.toString(), AsciiRenderer.ROUNDED, "cyan"));
        System.out.println(renderer.dim("  /process-monitors cancel <id>   Stop a monitor waking the agent; the process keeps running"));
        System.out.println();
    }

    private void showProcessOutput(String id) {
        if (id.isBlank()) {
            System.out.println("Usage: /process-output <id>");
            return;
        }
        String output = processManager.readOutput(id, 30);
        System.out.println(ascii.panel("Output: " + id, output, AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();
    }

    private void showProcessLogs(String cmd, String args) {
        Path wd = repl != null && repl.getWorkingDirectory() != null
                ? repl.getWorkingDirectory() : Path.of(System.getProperty("user.dir", "."));
        Path khome = KompileHome.homeDirectory().toPath();
        CoordinationStateManager coordinator = CoordinationStateManager.forCli(wd);
        try {
            ProcessLogBrowser.SlashResult res = ProcessLogBrowser.executeSlashCommand(
                    cmd, args, wd, khome, coordinator, processManager);
            String title = res.ok() ? "Process Logs" : "Process Logs Error";
            String color = res.ok() ? "cyan" : "red";
            System.out.println(ascii.panel(title, res.text(), AsciiRenderer.ROUNDED, color));
            System.out.println();
        } finally {
            coordinator.shutdown();
        }
    }

    private void showProcessStatus(String id) {
        if (id.isBlank()) {
            System.out.println("Usage: /process-status <id>");
            return;
        }
        BackgroundProcessManager.ProcessEntry entry = processManager.get(id);
        if (entry == null) {
            System.out.println(renderer.red("Process not found: ") + id);
            return;
        }

        StringBuilder body = new StringBuilder();
        body.append("Kind:        ").append(entry.getKind().label()).append("\n");
        body.append("State:       ").append(entry.getState()).append("\n");
        body.append("PID:         ").append(entry.getPid() > 0 ? String.valueOf(entry.getPid()) : "-").append("\n");
        body.append("Command:     ").append(entry.getCommand()).append("\n");
        body.append("Description: ").append(entry.getDescription()).append("\n");
        body.append("Started:     ").append(entry.getStartTime()).append("\n");
        if (entry.getEndTime() != null) {
            body.append("Ended:       ").append(entry.getEndTime()).append("\n");
        }
        body.append("Duration:    ").append(ProcessManagementTool.formatDuration(entry.getDuration())).append("\n");
        if (entry.getExitCode() != null) {
            body.append("Exit Code:   ").append(entry.getExitCode()).append("\n");
        }
        body.append("Output File: ").append(entry.getOutputFile()).append("\n");
        body.append("\nRecent Output:\n").append(indentProcessOutput(processManager.readOutput(id, 10)));
        if (!entry.getMetadata().isEmpty()) {
            body.append("\nMetadata:\n");
            entry.getMetadata().forEach((key, value) ->
                    body.append("  ").append(key).append(": ").append(value).append("\n"));
        }
        System.out.println(ascii.panel("Process Status: " + id, body.toString(), AsciiRenderer.ROUNDED, "cyan"));
        System.out.println();
    }

    private void toggleStatusBar() {
        boolean newState = !statusBar.isEnabled();
        statusBar.setEnabled(newState);
        if (newState) {
            System.out.println(renderer.green("  ✓ Status bar enabled"));
        } else {
            System.out.println(renderer.yellow("  ○ Status bar disabled"));
        }
    }

    // ========================================================================
    // Utility
    // ========================================================================

    private static String indentProcessOutput(String output) {
        StringBuilder sb = new StringBuilder();
        String text = output == null || output.isBlank() ? "(no output captured yet)" : output;
        for (String line : text.split("\\R", -1)) {
            sb.append("  ").append(line).append("\n");
        }
        return sb.toString();
    }

    static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen - 3) + "...";
    }
}
