package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.main.chat.BoundedLoopManager;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ContinueManager;
import ai.kompile.cli.main.chat.HarnessEvalGatewaySlashCommands;
import ai.kompile.cli.main.chat.MessageQueue;
import ai.kompile.cli.main.chat.PolicyEnforceManager;
import ai.kompile.cli.main.chat.ReminderManager;
import ai.kompile.cli.main.chat.ScheduledLoopManager;
import ai.kompile.cli.main.chat.SharedProcessMirror;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelCatalogSelection;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.SetupWizard;
import ai.kompile.cli.main.chat.mcp.SessionInsightsPanel;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.skill.SkillsMarkdownGenerator;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.BlobStoreTool;
import ai.kompile.cli.main.chat.tools.IntegrationsTool;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.GcTool;
import ai.kompile.cli.main.chat.tools.InsightsTool;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import ai.kompile.cli.main.chat.tools.ProcessManagementTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import ai.kompile.cli.main.usage.QuotaSampler;
import ai.kompile.cli.main.usage.UsageAlarmsCommand;
import ai.kompile.cli.main.usage.UsageCostCommand;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.extensions.ExtensionCommand;
import ai.kompile.cli.main.onboarding.HarnessOnboardingService;
import ai.kompile.cli.main.onboarding.KompileExplainService;
import picocli.CommandLine;
import ai.kompile.cli.insights.InsightReport;
import ai.kompile.cli.insights.InsightsConfig;
import ai.kompile.cli.insights.InsightsQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.function.Supplier;

/** Resolve raw user intent before provider initialization, memory, or supplemental context. */
public final class WebCommandResolver {
    private WebCommandResolver() { }
    public enum Status {
        MODEL_INPUT, COMPLETED, UNKNOWN_COMMAND, TERMINAL_REQUIRED,
        LIVE_SESSION_REQUIRED, NOT_YET_SUPPORTED, INTERACTION_REQUIRED, INVALID
    }
    /**
     * A resolved user intent. {@code data} carries structured command payload
     * (e.g. the {@code /model} menu or applied session state) for machine
     * consumers; it is {@code null} for plain-text-only outcomes.
     */
    public record Resolution(Status status, String command, String text, String modelPrompt, JsonNode data) {
        /** Compatibility constructor for callers compiled against the pre-data shape. */
        public Resolution(Status status, String command, String text, String modelPrompt) {
            this(status, command, text, modelPrompt, null);
        }
        public boolean isCommandOutcome() { return status != Status.MODEL_INPUT; }
        public int exitCode() {
            return switch (status) {
                case COMPLETED, INTERACTION_REQUIRED, MODEL_INPUT -> 0;
                case INVALID, UNKNOWN_COMMAND, TERMINAL_REQUIRED,
                        LIVE_SESSION_REQUIRED, NOT_YET_SUPPORTED -> 2;
            };
        }
    }

    public static Resolution resolve(WebChatInput input, Path directory) {
        return resolve(input, directory, new ChatSessionStateStore(), null);
    }

    /**
     * Who a web run acts as, from the flags it was started with: the agent it names, its
     * role, and whether it skips permission prompts.
     */
    public record RunPermissions(String agentName, String roleName, boolean skipPermissions, boolean managementBlocked) {
        public RunPermissions(String agentName, String roleName, boolean skipPermissions) {
            this(agentName, roleName, skipPermissions, false);
        }
    }

    /**
     * Resolve input for a web run started with {@code permissions}. A process command sent
     * between runs is then answered from the session's recorded processes, permitted as
     * the run itself would permit it.
     */
    public static Resolution resolve(WebChatInput input, Path directory, RunPermissions permissions) {
        return resolveInternal(input, () -> loadSkills(directory), new ChatSessionStateStore(), directory,
                null, null, permissions);
    }

    /** Resolve from the actual host options, preserving both configuration and principal. */
    public static Resolution resolveForRun(WebChatInput input, Path directory, ChatSessionStateStore stateStore,
                                           ChatConfig configOverride, RunPermissions permissions) {
        return resolveInternal(input, () -> loadSkills(directory),
                stateStore == null ? new ChatSessionStateStore() : stateStore, directory,
                configOverride == null ? null : () -> configOverride, null, permissions);
    }

    /** Headless entry: explicit store seam for tests and embedders. */
    public static Resolution resolve(WebChatInput input, Path directory, ChatSessionStateStore stateStore) {
        return resolve(input, directory, stateStore, null);
    }

    /**
     * Resolve with an explicit configuration override. {@code configOverride}
     * (typically the run's injected {@code Options.chatConfig()}) replaces the
     * on-disk config lookup when present, keeping command resolution free of
     * environment/network probing in embedded runs.
     */
    public static Resolution resolve(WebChatInput input, Path directory,
                                     ChatSessionStateStore stateStore, ChatConfig configOverride) {
        return resolve(input, directory, stateStore, configOverride, null);
    }

    /** Full seam: config override plus an explicit model-catalog store path (tests/embedders). */
    public static Resolution resolve(WebChatInput input, Path directory,
                                     ChatSessionStateStore stateStore, ChatConfig configOverride,
                                     Path modelCatalogStorePath) {
        ChatSessionStateStore store = stateStore == null ? new ChatSessionStateStore() : stateStore;
        return resolveInternal(input, () -> loadSkills(directory), store, directory,
                configOverride != null ? () -> configOverride : null, modelCatalogStorePath);
    }

    public static SkillRegistry loadSkills(Path directory) {
        SkillRegistry registry = new SkillRegistry();
        new CustomSkillLoader(directory).loadAll().values().forEach(registry::register);
        return registry;
    }

    /** Original seam, preserved for existing callers/tests. */
    static Resolution resolve(WebChatInput input, Supplier<SkillRegistry> skills) {
        return resolveInternal(input, skills, new ChatSessionStateStore(), null, () -> null, null);
    }

    static Resolution resolveInternal(WebChatInput input, Supplier<SkillRegistry> skills,
                                      ChatSessionStateStore stateStore, Path directory,
                                      Supplier<ChatConfig> configOverride, Path modelCatalogStorePath) {
        return resolveInternal(input, skills, stateStore, directory, configOverride, modelCatalogStorePath, null);
    }

    static Resolution resolveInternal(WebChatInput input, Supplier<SkillRegistry> skills,
                                      ChatSessionStateStore stateStore, Path directory,
                                      Supplier<ChatConfig> configOverride, Path modelCatalogStorePath,
                                      RunPermissions permissions) {
        // Headless session-configuration read: one quiet outcome with every config
        // menu aggregated. Never reaches a model turn and never touches rawInput.
        if (input.configQuery()) {
            return configSnapshot(input, stateStore, directory, configOverride, modelCatalogStorePath, permissions);
        }
        if (input.insightsQuery()) return insightsSnapshot(input, directory);
        if (input.workflowApprove() != null) return workflowApproval(input, directory);
        String raw = input.rawInput().stripLeading();
        if (!raw.startsWith("/")) return model(input.rawInput(), input);
        int end = 1;
        while (end < raw.length() && !Character.isWhitespace(raw.charAt(end))) end++;
        String name = raw.substring(1, end).toLowerCase(Locale.ROOT);
        String command = "/" + name;
        if (ChatCommandCatalog.isBuiltin(name)) {
            if ("help".equals(name)) return new Resolution(Status.COMPLETED, command, ChatCommandCatalog.webHelp(), null);
            if ("skills".equals(name)) return new Resolution(Status.COMPLETED, command,
                    SkillsMarkdownGenerator.generateCompact(skills.get().all()), null);
            if ("usage".equals(name)) {
                String usageArgs = raw.substring(end).strip();
                if (usageArgs.equalsIgnoreCase("alarms")
                        || usageArgs.toLowerCase(Locale.ROOT).startsWith("alarms ")) {
                    String alarmArgs = usageArgs.length() <= "alarms".length()
                            ? "" : usageArgs.substring("alarms".length()).strip();
                    return new Resolution(Status.COMPLETED, command, UsageAlarmsCommand.chatReport(alarmArgs), null);
                }
                if (!usageArgs.isBlank()) return new Resolution(Status.INVALID, command,
                        "Usage: /usage [alarms [provider] [--refresh]] (current provider's account allowance; /cost quota shows session/model/subagent shares)", null);
                ChatConfig config = sessionConfig(configOverride != null ? configOverride.get()
                        : ChatConfig.loadOrFromEnv(directory), stateStore, input.sessionId(), directory);
                var report = QuotaSampler.usageReport(config);
                String text = report.text();
                if (report.status() == VendorUsageService.Status.AVAILABLE && report.reading() != null) {
                    String breakdown = UsageCostCommand.usageQuotaBreakdown(report.reading(), directory, input.sessionId());
                    if (!breakdown.isEmpty()) text = text + "\n\n" + breakdown;
                } else {
                    String providerName = config == null ? null : config.getProvider();
                    String alarmLines = UsageAlarmsCommand.cachedWarningLinesForProvider(providerName, null);
                    if (!alarmLines.isEmpty()) text = text + "\n\n" + alarmLines;
                }
                return new Resolution(report.status() == VendorUsageService.Status.ERROR
                        ? Status.INVALID : Status.COMPLETED, command, text, null);
            }
            if ("cost".equals(name)) {
                return new Resolution(Status.COMPLETED, command, UsageCostCommand.chatReport(
                        raw.substring(end), directory, input.sessionId()), null);
            }
            if ("hooks".equals(name) || "permissions".equals(name)) {
                ToolContext principal = durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride);
                boolean manage = managementAllowed(directory, permissions, configOverride);
                String arguments = raw.substring(Math.min(end, raw.length()));
                return "hooks".equals(name) ? WebHooksSettings.resolve(arguments, principal, manage)
                        : WebPermissionSettings.resolve(arguments, principal, manage);
            }
            if ("subagent-config".equals(name)) {
                return WebHarnessSettings.subagents(raw.substring(Math.min(end, raw.length())));
            }
            if ("build-enforcer".equals(name)) {
                return WebHarnessSettings.buildEnforcer(raw.substring(Math.min(end, raw.length())));
            }
            if ("process-enforcer".equals(name)) {
                return WebHarnessSettings.processEnforcer(raw.substring(Math.min(end, raw.length())));
            }
            if ("test-milestones".equals(name)) {
                return WebTestMilestones.resolve(raw.substring(end), input.sessionId(), directory);
            }
            if ("subagents".equals(name)) {
                return new WebDurableSubagents().resolve(raw.substring(end), directory,
                        durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride));
            }
            if ("subagent-breakdown".equals(name)) {
                return WebTaskReports.subagentBreakdown(raw.substring(end), directory);
            }
            if ("progress-reports".equals(name) || "progress-reports-subagents".equals(name)) {
                return WebTaskReports.progressReports(raw.substring(end), input.sessionId(),
                        "progress-reports-subagents".equals(name));
            }
            if ("todos".equals(name) || name.startsWith("todos-")) {
                return WebTaskReports.todos(name, raw.substring(end), input.sessionId(), directory,
                        raw.substring(end).isBlank() ? null
                                : durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride));
            }
            if ("dashboard".equals(name) || name.startsWith("dashboard-")) {
                return WebTaskReports.dashboard(name, raw.substring(end), input.sessionId(), directory,
                        durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride),
                        () -> permissions != null && directory != null
                                && BackgroundProcessManager.isSafeSessionId(input.sessionId())
                                ? betweenRuns("processes", "", "/processes", input.sessionId(),
                                        permissions, stateStore, directory, configOverride)
                                : null);
            }
            if ("plan".equals(name)) {
                return resolvePlanCommand(raw.substring(end), command, input, stateStore, directory);
            }
            if ("timeline".equals(name)) {
                return WebTaskReports.timeline(command, raw.substring(end).strip(), input.sessionId(), directory,
                        durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride));
            }
            if ("stats".equals(name)) {
                return WebTaskReports.stats(raw.substring(end), input.sessionId(), directory,
                        durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride));
            }
            // Session reports, agent listings and broadcasts: the terminal's owners, this chat's session.
            String rest = raw.substring(end);
            switch (name) {
                case "diffs" -> { return WebSessionReports.diffs(rest, input.sessionId()); }
                case "sessions", "conversations" -> {
                    return WebSessionReports.conversations(command, rest, input.sessionId());
                }
                case "history", "transcript" -> { return WebSessionReports.transcript(command, rest, input.sessionId()); }
                case "recall" -> { return WebSessionReports.recall(rest, input.sessionId(), directory); }
                case "tools", "local-tools" -> {
                    return WebSessionReports.tools(command, rest, input.sessionId(), directory,
                            durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride),
                            routeConfig(input, stateStore, directory, configOverride));
                }
                case "agents", "local-agents" -> {
                    return WebSessionReports.agents(command, rest, input.sessionId(), directory,
                            durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride),
                            routeConfig(input, stateStore, directory, configOverride));
                }
                case "status" -> {
                    return WebSessionReports.status(rest, input.sessionId(), directory,
                            durablePrincipal(input.sessionId(), directory, permissions, stateStore, configOverride),
                            routeConfig(input, stateStore, directory, configOverride), stateStore);
                }
                case "roles" -> {
                    // The terminal's /roles opens the role wizard; web lists the same roster as bare /role.
                    if (!rest.isBlank()) return new Resolution(Status.INVALID, command,
                            "Usage: /roles (lists roles; /role <name> switches this chat's role)", null);
                    return resolveRoleCommand("", command, input, stateStore, directory);
                }
                case "ask", "agent-chat" -> {
                    // Local-mode terminal: both send the message to this chat's agent.
                    String message = rest.strip();
                    if (message.isEmpty()) return new Resolution(Status.INVALID, command, "Usage: " + command + " <message>", null);
                    return model(message, input);
                }
                case "message-broadcast" -> { return WebSessionReports.messageBroadcast(rest, input.sessionId(), directory); }
                case "loop-broadcast" -> { return WebSessionReports.loopBroadcast(rest, input.sessionId(), directory); }
                case "resources" -> {
                    return WebSessionCommands.resources(rest, directory, managementAllowed(directory, permissions, configOverride));
                }
                case "config" -> { return WebSessionCommands.config(rest, routeConfig(input, stateStore, directory, configOverride)); }
                case "auth" -> { return resolveAuthCommand(command, rest); }
                case "explain" -> { return resolveExplainCommand(command, rest, directory); }
                case "onboard" -> { return resolveOnboardCommand(command, rest, directory); }
                case "provider" -> { return WebSessionCommands.provider(rest, routeConfig(input, stateStore, directory, configOverride)); }
                case "crawl" -> { return WebSessionCommands.crawl(rest, managementAllowed(directory, permissions, configOverride)); }
                case "tool", "local-tool" -> {
                    return directTool(command, rest, input, permissions, stateStore, directory, configOverride);
                }
                case "title" -> { return WebMaintenanceCommands.title(rest, input.sessionId()); }
                case "memory" -> {
                    return WebMaintenanceCommands.memory(rest, input.sessionId(), directory,
                            managementAllowed(directory, permissions, configOverride));
                }
                case "compact" -> {
                    ObjectNode data = JsonUtils.standardMapper().createObjectNode();
                    data.put("action", "compact");
                    if (rest != null && !rest.isBlank()) {
                        data.put("focus", rest.strip());
                    }
                    return new Resolution(Status.COMPLETED, command, "Compacting conversation…", null, data);
                }
                case "auto-compact" -> {
                    // Shown from this chat's route; saved only into a file the user saved (savedConfig), never
                    // an env-derived or flag-overridden copy that would persist a route nobody chose.
                    ChatConfig shown = directory == null ? null
                            : configOverride != null ? configOverride.get() : ChatConfig.loadOrFromEnv(directory);
                    return WebMaintenanceCommands.autoCompact(rest, shown, () -> savedConfig(input.sessionId(), directory),
                            managementAllowed(directory, permissions, configOverride));
                }
                case "local-runtime" -> {
                    ChatConfig shown = directory == null ? null
                            : configOverride != null ? configOverride.get() : ChatConfig.loadOrFromEnv(directory);
                    return WebMaintenanceCommands.localRuntime(rest, shown,
                            managementAllowed(directory, permissions, configOverride));
                }
                case "mcp" -> { return WebMaintenanceCommands.mcp(rest, directory); }
                case "gc" -> { return gc(command, rest, input, permissions, stateStore, directory, configOverride); }
                case "blob-store" -> { return blobStore(command, rest, input, permissions, stateStore, directory, configOverride); }
                case "sources", "source" -> { return sources(command, rest, input, permissions, stateStore, directory, configOverride); }
                case "integrations", "integration" -> { return integrations(command, rest, input, permissions, stateStore, directory, configOverride); }
                case "eval" -> { return evalCommand(command, rest, directory); }
                case "model-workflows" -> {
                    var outcome = ai.kompile.cli.main.models.ModelWorkflowService.handleSlashCommand(
                            rest,
                            KompileHome.homeDirectory().toPath().toAbsolutePath().normalize(),
                            KompileHome.installDirectory().toPath().toAbsolutePath().normalize());
                    return new Resolution(
                            outcome.ok() ? Status.COMPLETED : Status.INVALID,
                            command,
                            outcome.text(),
                            null,
                            outcome.data());
                }
                case "extension", "extensions", "plugin", "plugins" -> {
                    return resolveExtensionCommand(command, rest, managementAllowed(directory, permissions, configOverride));
                }
                case "process-logs", "process-log" -> {
                    return resolveProcessLogsCommand(command, rest, directory);
                }
                case "agent", "local-agent" -> {
                    String current = null;
                    if (directory != null && BackgroundProcessManager.isSafeSessionId(input.sessionId())) {
                        RunPermissions run = permissions == null ? new RunPermissions(null, null, false) : permissions;
                        current = runAgent(runAgents(directory), input.sessionId(), run, stateStore, directory, configOverride);
                    }
                    return WebMaintenanceCommands.agent(command, rest, current);
                }
                case "mode" -> { return resolveModeCommand(rest, command, input, stateStore, directory); }
                // The terminal's /enforce and /enforcer are the /judge grammar; the reply keeps the name typed.
                case "enforce", "enforcer" -> {
                    Resolution judged = resolveJudgeCommand("judge", rest, command, input, stateStore, directory);
                    return new Resolution(judged.status(), command, judged.text(), judged.modelPrompt(), judged.data());
                }
                default -> { }
            }
            if ("model".equals(name)) {
                return resolveModelCommand(raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory, configOverride,
                        modelCatalogStorePath);
            }
            if ("role".equals(name)) {
                return resolveRoleCommand(raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory);
            }
            if ("thinking".equals(name)) {
                return resolveThinkingCommand(raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory, configOverride);
            }
            if ("fast".equals(name)) {
                return resolveFastCommand(raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory, configOverride);
            }
            if ("ultracode".equals(name)) {
                return resolveUltracodeCommand(raw.substring(Math.min(end, raw.length())),
                        command, directory, configOverride);
            }
            if ("reminder".equals(name) || "reminder-global".equals(name)
                    || "loop".equals(name) || "loop-global".equals(name)) {
                return resolvePersistenceCommand(name,
                        raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory);
            }
            if ("loop-bounded".equals(name)) {
                return resolveBoundedLoopCommand(
                        stripQuotes(raw.substring(Math.min(end, raw.length())).strip()),
                        command, input.sessionId());
            }
            if ("policy-enforce".equals(name) || "policy-enforce-global".equals(name)) {
                return resolvePolicyEnforceCommand(name.endsWith("-global"),
                        stripQuotes(raw.substring(Math.min(end, raw.length())).strip()),
                        command, input.sessionId(), directory);
            }
            if ("continue".equals(name)) {
                return resolveContinueCommand(
                        raw.substring(Math.min(end, raw.length())), command, directory);
            }
            if ("continue-trigger".equals(name)) {
                return resolveContinueTriggerCommand(
                        raw.substring(Math.min(end, raw.length())), command, directory);
            }
            if ("judge".equals(name) || "judge-global".equals(name)) {
                return resolveJudgeCommand(name,
                        raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory);
            }
            if (name.startsWith("queue")) {
                return resolveQueueCommand(name,
                        raw.substring(Math.min(end, raw.length())),
                        command, input, stateStore, directory);
            }
            if ("clear".equals(name)) {
                String clearArgs = stripQuotes(raw.substring(Math.min(end, raw.length())).strip());
                if (!clearArgs.isEmpty()) {
                    return new Resolution(Status.INVALID, command,
                            "Usage: /clear (no arguments). The previous transcript stays "
                                    + "resumable; nothing was changed.", null);
                }
                return resolveClearCommand(command, input, stateStore, directory);
            }
            if (ChatCommandCatalog.isLiveRunCommand(name) && permissions != null && directory != null
                    && BackgroundProcessManager.isSafeSessionId(input.sessionId())) {
                return betweenRuns(name, raw.substring(end).strip(), command, input.sessionId(),
                        permissions, stateStore, directory, configOverride);
            }
            Status status = Status.valueOf(ChatCommandCatalog.webSupport(name).name());
            String alternative = WebMaintenanceCommands.alternative(name);
            if (alternative != null) return new Resolution(status, command, alternative, null);
            String message = switch (status) {
                case TERMINAL_REQUIRED -> command + " requires the interactive terminal; no action was performed.";
                case LIVE_SESSION_REQUIRED -> ChatCommandCatalog.isLiveRunCommand(name)
                        ? command + " works during a live run: send it while the agent is working. Between runs no harness is running, so no action was performed."
                        : command + " requires a durable live-session runtime, not yet supported by web input; no state was changed.";
                default -> command + " is not yet supported by web input; no action was performed.";
            };
            return new Resolution(status, command, message, null);
        }
        // Only raw arguments are expanded. Supplemental context cannot become skill arguments.
        var skill = skills.get().get(name);
        if (skill == null) return new Resolution(Status.UNKNOWN_COMMAND, command,
                "Unknown command: " + command + ". Use /help or /skills.", null);
        int argsStart = end;
        while (argsStart < raw.length() && Character.isWhitespace(raw.charAt(argsStart))) argsStart++;
        String arguments = raw.substring(argsStart);
        String expanded = "<skill name=\"" + skill.getName() + "\">\n"
                + skill.expandTemplate(arguments) + "\n</skill>";
        return model(expanded, input);
    }

    /**
     * A gate approval sent between runs, as {@code /workflow approve} is in the terminal. No
     * harness holds the team, so the approval is recorded in the session's workflow record,
     * which its next run restores. It is refused when the session has no team, or when the
     * team it recorded can no longer be resolved.
     */
    private static Resolution workflowApproval(WebChatInput input, Path directory) {
        String command = "/workflow approve";
        if (directory == null || !BackgroundProcessManager.isSafeSessionId(input.sessionId())) {
            return new Resolution(Status.INVALID, command,
                    "A gate approval needs this session's id and project; nothing was approved.", null);
        }
        try {
            WorkflowSessionContext team = WorkflowSessionContext.recorded(input.sessionId(), directory);
            if (team == null) {
                return new Resolution(Status.INVALID, command, "This session has no workflow team.", null);
            }
            String gate = team.approve(input.workflowApprove());
            // Recording is best effort; a run only sees the approval once it is recorded.
            if (!WorkflowSessionContext.satisfiedGates(input.sessionId()).contains(gate)) {
                return new Resolution(Status.INVALID, command,
                        "Could not record the approval of gate '" + gate + "'; nothing was approved.", null);
            }
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("menu", "workflow").put("workflow", team.workflowName()).put("gate", gate);
            ArrayNode approved = data.putArray("approved");
            new TreeSet<>(team.enforcement().satisfiedGates()).forEach(approved::add);
            return new Resolution(Status.COMPLETED, command,
                    "Approved gate '" + gate + "' for workflow '" + team.workflowName() + "'.", null, data);
        } catch (IOException | IllegalArgumentException refused) {
            return new Resolution(Status.INVALID, command, refused.getMessage(), null);
        }
    }

    private static Resolution resolveProcessLogsCommand(String command, String rest, Path directory) {
        Path workDir = directory != null ? directory : Path.of(System.getProperty("user.dir", "."));
        Path khome = KompileHome.homeDirectory().toPath();
        CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
        try {
            ProcessLogBrowser.SlashResult res = ProcessLogBrowser.executeSlashCommand(
                    command, rest, workDir, khome, coordinator, null);
            return new Resolution(
                    res.ok() ? Status.COMPLETED : Status.INVALID,
                    command,
                    res.text(),
                    null,
                    res.data());
        } finally {
            coordinator.shutdown();
        }
    }

    /**
     * A live-run command sent between runs. No harness is running, so it answers from the
     * processes this session's runs recorded and those other sessions share. The agent or
     * role and the approvals are the run's own, and ASK fails closed as it does in a run.
     */
    private static Resolution betweenRuns(String name, String arg, String command, String sessionId,
                                          RunPermissions permissions, ChatSessionStateStore stateStore,
                                          Path directory, Supplier<ChatConfig> configOverride) {
        AgentRegistry agents = runAgents(directory);
        String agent = runAgent(agents, sessionId, permissions, stateStore, directory, configOverride);
        if (agent == null) {
            return new Resolution(Status.INVALID, command, "Role not found: " + permissions.roleName(), null);
        }
        PermissionService permissionService = runPermissionService(sessionId, permissions, directory);
        ToolContext context = new ToolContext(sessionId, agents.get(agent), permissionService, directory, null);
        // Coordination first, as in a run: it creates the project's .kompile directory, where
        // the session's process logs and history are rooted.
        CoordinationStateManager coordinator = CoordinationStateManager.forCli(directory);
        try (BackgroundProcessManager processes = new BackgroundProcessManager(sessionId, directory);
             SharedProcessMirror shared = new SharedProcessMirror(processes, coordinator, sessionId)) {
            // Only a kill changes what the history records; the other commands only read it.
            if ("process-kill".equals(name)) {
                processes.enableSessionHistory();
            } else {
                processes.restoreSessionHistory();
            }
            shared.pollOnce();
            WebHarnessControls.Answer answer = WebHarnessControls.betweenRuns(name, arg, processes,
                    WebHarnessControls.processControl(new ProcessManagementTool(processes, coordinator), context));
            return new Resolution(answer.ok() ? Status.COMPLETED : Status.INVALID, command, answer.text(), null);
        } finally {
            coordinator.shutdown();
        }
    }

    /** The agents a run can act as: built-ins, the project's custom agents and its roles. */
    private static AgentRegistry runAgents(Path directory) {
        AgentRegistry agents = new AgentRegistry();
        new CustomAgentLoader(directory).loadAll().values().forEach(agents::register);
        return agents;
    }

    /** The agent this chat's run acts as (its named agent or role, else its durable role); null for a missing role. */
    private static String runAgent(AgentRegistry agents, String sessionId, RunPermissions permissions,
                                   ChatSessionStateStore stateStore, Path directory, Supplier<ChatConfig> configOverride) {
        String roleName = permissions.roleName();
        String durableRole = roleName == null || roleName.isBlank()
                ? stateStore.loadRole(sessionId, directory) : null;
        return HeadlessAgentRunner.localTurnAgent(agents, new RoleManager(directory), roleName,
                durableRole, defaultAgent(permissions, directory, configOverride));
    }

    /** The run's approvals: its skip flag and the session's saved rules; ASK fails closed, as no one can answer it. */
    private static PermissionService runPermissionService(String sessionId, RunPermissions permissions, Path directory) {
        PermissionService permissionService = new PermissionService();
        permissionService.setAutoApproveAll(permissions.skipPermissions());
        WebPermissionSettings.apply(sessionId, directory, permissionService);
        permissionService.setPromptListener(ignored -> permissionService.submitPromptResponse("deny"));
        return permissionService;
    }

    /**
     * Web {@code /gc}: the terminal's grammar, run as one gc tool call with the run's agent and
     * approvals. Dry runs and reports are open; applying needs management permission.
     */
    private static Resolution gc(String command, String rest, WebChatInput input, RunPermissions permissions,
                                 ChatSessionStateStore stateStore, Path directory, Supplier<ChatConfig> configOverride) {
        GcTool.Command parsed = GcTool.parseCommand(rest);
        if (!parsed.runs()) {
            return new Resolution(GcTool.COMMAND_HELP.equals(parsed.message()) ? Status.COMPLETED : Status.INVALID,
                    command, parsed.message(), null);
        }
        if (parsed.changes() && !managementAllowed(directory, permissions, configOverride)) {
            return new Resolution(Status.INVALID, command, "Applying " + command + " changes needs management "
                    + "permission in this chat; without --yes it is a dry run. Nothing was changed.", null);
        }
        Resolution run = directTool(command, "gc " + parsed.params(), input, permissions, stateStore, directory, configOverride);
        if (!parsed.dryRunNotice() || run.status() != Status.COMPLETED) return run;
        return new Resolution(run.status(), command, "Dry run — add --yes to apply.\n" + run.text(), null, run.data());
    }

    /** Web {@code /blob-store}: shares {@link BlobStoreTool}'s grammar; mutations require management permission. */
    private static Resolution blobStore(String command, String rest, WebChatInput input, RunPermissions permissions,
                                        ChatSessionStateStore stateStore, Path directory, Supplier<ChatConfig> configOverride) {
        BlobStoreTool.Command parsed = BlobStoreTool.parseCommand(rest);
        if (parsed.interactiveSetup()) {
            return new Resolution(Status.INVALID, command,
                    "/blob-store setup requires an interactive terminal. Use /blob-store add <name> provider=... instead.", null);
        }
        if (!parsed.runs()) {
            return new Resolution(BlobStoreTool.COMMAND_HELP.equals(parsed.message()) ? Status.COMPLETED : Status.INVALID,
                    command, parsed.message(), null);
        }
        if (parsed.changes() && !managementAllowed(directory, permissions, configOverride)) {
            return new Resolution(Status.INVALID, command, "Applying " + command + " changes needs management "
                    + "permission in this chat. Nothing was changed.", null);
        }
        Resolution run = directTool(command, "blob_store " + parsed.params(), input, permissions, stateStore, directory, configOverride);
        if (!parsed.dryRunNotice() || run.status() != Status.COMPLETED) return run;
        return new Resolution(run.status(), command, "Dry run — add --yes to apply.\n" + run.text(), null, run.data());
    }

    /** Web {@code /sources}: shares {@link SourcesTool}'s grammar; mutations require management permission. */
    private static Resolution sources(String command, String rest, WebChatInput input, RunPermissions permissions,
                                      ChatSessionStateStore stateStore, Path directory, Supplier<ChatConfig> configOverride) {
        SourcesTool.Command parsed = SourcesTool.parseCommand(rest);
        if (!parsed.runs()) {
            return new Resolution(SourcesTool.COMMAND_HELP.equals(parsed.message()) ? Status.COMPLETED : Status.INVALID,
                    command, parsed.message(), null);
        }
        if (parsed.changes() && !managementAllowed(directory, permissions, configOverride)) {
            return new Resolution(Status.INVALID, command, "Applying " + command + " changes needs management "
                    + "permission in this chat. Nothing was changed.", null);
        }
        Resolution run = directTool(command, "sources " + parsed.params(), input, permissions, stateStore, directory, configOverride);
        if (!parsed.dryRunNotice() || run.status() != Status.COMPLETED) return run;
        return new Resolution(run.status(), command, "Dry run — add --yes to apply.\n" + run.text(), null, run.data());
    }

    /** Web {@code /eval}: delegates to {@link HarnessEvalGatewaySlashCommands#handleEval} for both suite and built-in evals. */
    private static Resolution evalCommand(String command, String rest, Path directory) {
        var baos = new java.io.ByteArrayOutputStream();
        try (var ps = new java.io.PrintStream(baos, true, java.nio.charset.StandardCharsets.UTF_8)) {
            HarnessEvalGatewaySlashCommands.handleEval(rest, directory != null ? directory : Path.of("."), ps);
        }
        String text = baos.toString(java.nio.charset.StandardCharsets.UTF_8).stripTrailing();
        return new Resolution(Status.COMPLETED, command, text.isEmpty() ? "(no output)" : text, null);
    }

    private static Resolution integrations(String command, String rest, WebChatInput input, RunPermissions permissions,
                                           ChatSessionStateStore stateStore, Path directory, Supplier<ChatConfig> configOverride) {
        IntegrationsTool.Command parsed = IntegrationsTool.parseCommand(rest);
        if (parsed.interactiveAuth()) {
            ObjectNode data = JsonUtils.standardMapper().createObjectNode().put("menu", "auth");
            String action = parsed.interactiveAction();
            String target = parsed.interactiveTarget();
            if ("erp".equals(action)) {
                data.put("tab", "erp");
            } else if ("obsidian-token".equals(action)) {
                data.put("tab", "obsidian");
            } else {
                data.put("tab", "integration");
                if (target != null && !target.isBlank()) {
                    data.put("provider", target.trim().toLowerCase(Locale.ROOT));
                }
            }
            String text = "Opening Provider Accounts & Sign-In (" + data.path("tab").asText("integration")
                    + " tab)" + (target != null && !target.isBlank() ? " for `" + target + "`" : "")
                    + " to enter credentials safely outside chat.";
            return new Resolution(Status.COMPLETED, command, text, null, data);
        }
        if (!parsed.runs()) {
            return new Resolution(IntegrationsTool.COMMAND_HELP.equals(parsed.message()) ? Status.COMPLETED : Status.INVALID,
                    command, parsed.message(), null);
        }
        if (parsed.changes() && !managementAllowed(directory, permissions, configOverride)) {
            return new Resolution(Status.INVALID, command, "Applying " + command + " changes needs management "
                    + "permission in this chat. Nothing was changed.", null);
        }
        return directTool(command, "integrations " + parsed.params(), input, permissions, stateStore, directory, configOverride);
    }

    /** Web {@code /auth [provider]}: opens the web Provider Accounts & Sign-In UI backed by {@code kompile auth}. */
    private static Resolution resolveAuthCommand(String command, String rest) {
        String provider = rest == null ? "" : rest.strip();
        ObjectNode data = JsonUtils.standardMapper().createObjectNode().put("menu", "auth");
        if (!provider.isEmpty()) {
            data.put("provider", provider.split("\\s+")[0]);
        }
        String text = provider.isEmpty()
                ? "Opening Provider Accounts & Sign-In (backed by `kompile auth`)."
                : "Opening Provider Accounts & Sign-In for `" + provider.split("\\s+")[0] + "`.";
        return new Resolution(Status.COMPLETED, command, text, null, data);
    }

    /** Web {@code /explain [section] [--probe-peers] [--json]}: renders the authoritative CLI explainer. */
    private static Resolution resolveExplainCommand(String command, String rest, Path directory) {
        try {
            String trimmed = rest == null ? "" : rest.strip();
            String section = "all";
            boolean probePeers = false;
            boolean asJson = false;
            if (!trimmed.isEmpty()) {
                for (String token : trimmed.split("\\s+")) {
                    if ("--probe-peers".equals(token)) probePeers = true;
                    else if ("--json".equals(token)) asJson = true;
                    else if (!token.startsWith("-")) section = token;
                }
            }
            Path workDir = directory != null ? directory : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
            KompileExplainService service = new KompileExplainService(KompileHome.homeDirectory().toPath(), workDir, null);
            ObjectNode report = service.explain(section, probePeers);
            String rendered = asJson ? report.toPrettyString() : KompileExplainService.formatText(report);
            return new Resolution(Status.COMPLETED, command, rendered, null, report);
        } catch (Exception e) {
            return new Resolution(Status.INVALID, command, "Explain failed: " + e.getMessage(), null);
        }
    }

    /** Web {@code /onboard [status] [--probe-peers]}: inspects detected harnesses, conversation sources, and peers. */
    private static Resolution resolveOnboardCommand(String command, String rest, Path directory) {
        try {
            boolean probePeers = rest != null && rest.contains("--probe-peers");
            Path workDir = directory != null ? directory : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
            HarnessOnboardingService service = new HarnessOnboardingService(KompileHome.homeDirectory().toPath(), workDir, null);
            ObjectNode report = service.inspect(probePeers);
            return new Resolution(Status.COMPLETED, command, report.toPrettyString(), null, report);
        } catch (Exception e) {
            return new Resolution(Status.INVALID, command, "Onboard inspection failed: " + e.getMessage(), null);
        }
    }

    /** Web {@code /extension [list|inspect|install|remove]}: delegates to Picocli {@link ExtensionCommand}. */
    private static Resolution resolveExtensionCommand(String command, String rest, boolean allowMutation) {
        String trimmed = rest == null ? "" : rest.strip();
        if ("help".equalsIgnoreCase(trimmed) || "--help".equals(trimmed) || "-h".equals(trimmed)) {
            return new Resolution(Status.COMPLETED, command,
                    "Usage: /extension [list | inspect <id> [--json] | install <dir|zip|https-url> [--replace] [--sha256 <hex>] | remove <id>]",
                    null);
        }
        String[] args = trimmed.isEmpty() || "list".equalsIgnoreCase(trimmed)
                ? new String[0]
                : trimmed.split("\\s+");
        if (args.length > 0 && ("install".equalsIgnoreCase(args[0]) || "remove".equalsIgnoreCase(args[0])) && !allowMutation) {
            return new Resolution(Status.INVALID, command,
                    "Installing or removing extensions needs management permission in this chat. Nothing was changed.", null);
        }
        StringWriter outBuf = new StringWriter();
        StringWriter errBuf = new StringWriter();
        CommandLine cmd = new CommandLine(new ExtensionCommand());
        cmd.setOut(new PrintWriter(outBuf, true));
        cmd.setErr(new PrintWriter(errBuf, true));
        int rc = cmd.execute(args);
        String outText = outBuf.toString().trim();
        String errText = errBuf.toString().trim();
        String combined = !outText.isEmpty() && !errText.isEmpty() ? outText + "\n" + errText
                : !outText.isEmpty() ? outText : !errText.isEmpty() ? errText : (rc == 0 ? "Done." : command + " exited with code " + rc);
        return new Resolution(rc == 0 ? Status.COMPLETED : Status.INVALID, command, combined, null);
    }

    /**
     * Web {@code /mode}: the terminal's planning switch, over the same durable plan mode as
     * {@code /plan}. Passthrough and local are chosen elsewhere on web.
     */
    private static Resolution resolveModeCommand(String argumentRegion, String command, WebChatInput input,
                                                 ChatSessionStateStore store, Path directory) {
        String mode = (argumentRegion == null ? "" : argumentRegion).strip().toLowerCase(Locale.ROOT);
        return switch (mode) {
            case "" -> resolvePlanCommand("", command, input, store, directory);
            case "plan", "planning" -> resolvePlanCommand("on", command, input, store, directory);
            case "standard", "normal" -> resolvePlanCommand("off", command, input, store, directory);
            case "passthrough" -> new Resolution(Status.INVALID, command, "Native agents (Claude Code, Codex, ...) are "
                    + "chosen in the agent menu. Nothing was changed.", null);
            case "local" -> new Resolution(Status.INVALID, command, "Web chats already run locally. Nothing was changed.", null);
            default -> new Resolution(Status.INVALID, command,
                    "Usage: /mode standard|plan (bare /mode reports planning mode). Nothing was changed.", null);
        };
    }

    /** {@code /tool} and {@code /local-tool} between runs: one call as the run's agent, with the run's approvals. */
    private static Resolution directTool(String command, String rest, WebChatInput input, RunPermissions permissions,
                                         ChatSessionStateStore stateStore, Path directory,
                                         Supplier<ChatConfig> configOverride) {
        if (rest.isBlank()) return new Resolution(Status.INVALID, command, WebSessionCommands.TOOL_USAGE, null);
        if (directory == null || !BackgroundProcessManager.isSafeSessionId(input.sessionId())) {
            return new Resolution(Status.INVALID, command, command + " needs this chat's session and workspace; nothing was run.", null);
        }
        RunPermissions run = permissions == null ? new RunPermissions(null, null, false) : permissions;
        AgentRegistry agents = runAgents(directory);
        String agent = runAgent(agents, input.sessionId(), run, stateStore, directory, configOverride);
        if (agent == null || agents.get(agent) == null) {
            return new Resolution(Status.INVALID, command, "Role not found: " + run.roleName() + "; nothing was run.", null);
        }
        for (RoleConfig role : new RoleManager(directory).getAllRoles()) agents.registerRole(role);
        return WebSessionCommands.tool(command, rest, input.sessionId(), directory, agents.get(agent), agents,
                runPermissionService(input.sessionId(), run, directory), routeConfig(input, stateStore, directory, configOverride));
    }

    /**
     * Web {@code /plan}: the terminal's grammar (bare reports, on|enable|true, off|disable|false),
     * persisted per session id + working directory so every later run of this chat plans first.
     */
    private static Resolution resolvePlanCommand(String argumentRegion, String command, WebChatInput input,
                                                 ChatSessionStateStore store, Path directory) {
        String rest = (argumentRegion == null ? "" : argumentRegion).strip().toLowerCase(Locale.ROOT);
        if (directory == null || !BackgroundProcessManager.isSafeSessionId(input.sessionId())) {
            return new Resolution(Status.INVALID, command, "/plan needs this chat's session and workspace; nothing was changed.", null);
        }
        Boolean wanted;
        switch (rest) {
            case "" -> wanted = null;
            case "on", "enable", "true" -> wanted = Boolean.TRUE;
            case "off", "disable", "false" -> wanted = Boolean.FALSE;
            default -> {
                return new Resolution(Status.INVALID, command,
                        "Usage: /plan on | /plan off (bare /plan reports the state). Nothing was changed.", null);
            }
        }
        boolean current = store.loadPlanMode(input.sessionId(), directory);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode().put("menu", "plan");
        if (wanted == null) {
            data.put("planMode", current);
            return new Resolution(Status.COMPLETED, command, "Planning mode: " + (current ? "on" : "off"), null, data);
        }
        ChatSessionStateStore.SaveResult saved = store.updatePlanMode(input.sessionId(), directory, wanted);
        if (!saved.applied()) {
            return new Resolution(Status.INVALID, command, "Planning mode could not be saved; nothing was changed.", null);
        }
        data.put("planMode", wanted);
        return new Resolution(Status.COMPLETED, command, wanted
                ? "Planning mode enabled: each message is planned read-only with the planner, then executed."
                : "Planning mode disabled: messages go directly to the agent.", null, data);
    }

    /** A read-only principal, without starting tools, a model, coordination, or a transcript. */
    static ToolContext durablePrincipal(String sessionId, Path directory, RunPermissions permissions,
                                                 ChatSessionStateStore store, Supplier<ChatConfig> configOverride) {
        if (directory == null) return null;
        try {
            RunPermissions run = permissions == null ? new RunPermissions(null, null, false) : permissions;
            AgentRegistry agents = new AgentRegistry();
            new CustomAgentLoader(directory).loadAll().values().forEach(agents::register);
            RoleManager roles = new RoleManager(directory);
            String durableRole = run.roleName() == null || run.roleName().isBlank()
                    ? store.loadRole(sessionId, directory) : null;
            if (durableRole != null && !durableRole.isBlank() && roles.getRole(durableRole) == null) return null;
            String agent = HeadlessAgentRunner.localTurnAgent(agents, roles, run.roleName(), durableRole,
                    defaultAgent(run, directory, configOverride));
            if (agent == null || agents.get(agent) == null) return null;
            PermissionService permissionService = new PermissionService();
            permissionService.setAutoApproveAll(false);
            if (sessionId != null && !sessionId.isBlank()) WebPermissionSettings.apply(sessionId, directory, permissionService);
            permissionService.setPromptListener(ignored -> permissionService.submitPromptResponse("deny"));
            return new ToolContext(sessionId, agents.get(agent), permissionService, directory, null);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /**
     * The chat config file a web change is written to: the chat's pinned session settings (what its
     * runs use first), else the project or global config file. Null when the route only comes from
     * the environment, so there is no file the user saved.
     */
    static ChatConfig savedConfig(String sessionId, Path directory) {
        if (directory == null) return null;
        ChatConfig pinned = sessionId != null && sessionId.matches("[A-Za-z0-9_-]+") ? ChatConfig.loadSession(sessionId) : null;
        return pinned != null ? pinned : ChatConfig.loadEffective(directory);
    }

    /** Whether this chat may change shared state: a local standard route, never an unknown one. */
    private static boolean managementAllowed(Path directory, RunPermissions permissions, Supplier<ChatConfig> override) {
        if (permissions != null && permissions.managementBlocked()) return false;
        ChatConfig config = override != null ? override.get() : ChatConfig.loadOrFromEnv(directory == null ? Path.of(".") : directory);
        return config != null && "standard".equalsIgnoreCase(config.getChatMode())
                && !config.isKompileServer() && !config.isOpenCodeNative();
    }

    /** The agent a local run defaults to: the one it names, else the configured default, else coder. */
    private static String defaultAgent(RunPermissions permissions, Path directory,
                                       Supplier<ChatConfig> configOverride) {
        if (permissions.agentName() != null && !permissions.agentName().isBlank()) {
            return permissions.agentName();
        }
        ChatConfig config = configOverride != null ? configOverride.get() : ChatConfig.loadOrFromEnv(directory);
        return HeadlessAgentRunner.firstNonBlank(config == null ? null : config.getDefaultAgent(), "coder");
    }

    /**
     * Web {@code /model}: the bare form returns the local catalog menu (with any
     * persisted session selection marked current); the explicit form validates
     * the id and persists the selection durably for this session. Always a
     * command outcome — never reaches a model turn.
     */
    private static Resolution resolveModelCommand(
            String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory, Supplier<ChatConfig> configOverride,
            Path modelCatalogStorePath) {
        String rest = argumentRegion == null ? "" : argumentRegion.strip();
        String[] action = rest.split("\\s+", 2);
        if ("failover".equals(action[0]) || "ladder".equals(action[0])) {
            return WebHarnessSettings.ladder(action.length == 2 ? action[1] : "", input.sessionId(), directory, false);
        }
        ChatConfig config = configOverride != null ? configOverride.get()
                : ChatConfig.loadOrFromEnv(directory == null ? Path.of(".") : directory);
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();
        config = sessionConfig(config, store, sessionId, directory);
        if (rest.isEmpty()) {
            String persisted = sessionId == null ? null : store.loadModel(sessionId, directory);
            return modelMenu(command, config, persisted, WebModelCatalog.discover(config),
                    modelCatalogStorePath);
        }
        // "vendor:model" switches provider AND model (the web form of the
        // interactive picker's vendor page). A bare argument is a vendor name
        // when it matches a switchable vendor (its model menu is returned);
        // otherwise it is validated against the CURRENT provider as before.
        int vendorSeparator = rest.indexOf(':');
        // Native frameworks are vendors too: switching to one moves the chat onto that framework.
        String vendorPart = vendorSeparator > 0 ? rest.substring(0, vendorSeparator).trim() : rest;
        if (WebModelCatalog.frameworkVendor(config, vendorPart)) {
            return HeadlessPassthroughRunner.frameworkModel(command, config == null ? new ChatConfig() : config,
                    sessionId, directory == null ? Path.of(".") : directory, vendorPart,
                    vendorSeparator > 0 ? rest.substring(vendorSeparator + 1).strip() : "", WebModelCatalog::discover, store);
        }
        if (vendorSeparator > 0) {
            return applyVendorModelSelection(rest, command, config, store, sessionId, directory);
        }
        if (WebModelCatalog.canonicalVendor(config, rest) != null) {
            return vendorModelMenu(command, config, WebModelCatalog.canonicalVendor(config, rest));
        }
        return applyModelSelection(rest, command, config, store, sessionId, directory,
                modelCatalogStorePath);
    }

    private static Resolution modelMenu(String command, ChatConfig config, String persistedModel,
                                        ModelDiscovery.Result discovery, Path modelCatalogStorePath) {
        WebModelCatalog.Listing listing = WebModelCatalog.listing(config, discovery, modelCatalogStorePath);
        // A persisted explicit selection is the effective current model for this
        // session; otherwise the configured model is.
        String current = persistedModel != null ? persistedModel
                : listing.currentModel();
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "model");
        data.put("currentModel", current);
        data.put("provider", listing.provider());
        if (persistedModel != null && !persistedModel.equals(listing.currentModel())) {
            data.put("persistedForSession", true);
        }
        data.put("liveListingAvailable", listing.liveListingAvailable());
        // Switchable vendors and native frameworks — the web mirror of the interactive
        // picker's vendor page. Selection uses /model <vendor>:<model>.
        WebModelCatalog.putVendors(data, config);
        List<ai.kompile.cli.main.models.LocalModelManagerService.RunningServer> warmLocalServers =
                "kompile-local".equalsIgnoreCase(listing.provider())
                        ? ai.kompile.cli.main.models.LocalModelManagerService.activeRunningServers(
                                ai.kompile.cli.common.KompileHome.homeDirectory().toPath())
                        : List.of();
        String note = listing.note();
        if ((note == null || note.isBlank()) && "kompile-local".equalsIgnoreCase(listing.provider())
                && !listing.entries().isEmpty()) {
            note = localModelRuntimeNote(current, warmLocalServers);
        }
        if (note != null && !note.isBlank()) {
            data.put("note", note);
        }
        ArrayNode models = data.putArray("models");
        for (WebModelCatalog.Entry entry : listing.entries()) {
            ObjectNode model = models.addObject();
            model.put("id", entry.id());
            boolean warm = isWarmLocalModel(entry.id(), warmLocalServers);
            String baseDisplay = entry.display() != null && !entry.display().equals(entry.id())
                    ? entry.display() : entry.id();
            if (warm) {
                model.put("display", baseDisplay + " (loaded)");
            } else if (entry.display() != null && !entry.display().equals(entry.id())) {
                model.put("display", entry.display());
            }
            if (entry.contextLimit() != null && entry.contextLimit() > 0) {
                model.put("contextLimit", entry.contextLimit());
            }
            if (current != null && current.equalsIgnoreCase(entry.id())) {
                model.put("current", true);
            }
        }
        StringBuilder text = new StringBuilder("Available models for provider '")
                .append(listing.provider() == null || listing.provider().isBlank()
                        ? "(unconfigured)" : listing.provider())
                .append("':");
        if (listing.entries().isEmpty()) {
            text.append("\n  (no models listed")
                    .append(listing.note() == null || listing.note().isBlank() ? "" : ": " + listing.note())
                    .append(")");
        } else {
            for (WebModelCatalog.Entry entry : listing.entries()) {
                text.append("\n  ")
                        .append(current != null && current.equalsIgnoreCase(entry.id()) ? "* " : "  ")
                        .append(entry.id());
                if (entry.contextLimit() != null && entry.contextLimit() > 0) {
                    text.append("  (context ").append(entry.contextLimit()).append(")");
                }
            }
        }
        text.append("\nSelect with: /model <id>; /model <vendor>:<model> switches provider; "
                + "/model <vendor> lists that vendor's models.");
        return new Resolution(Status.INTERACTION_REQUIRED, command, text.toString(), null, data);
    }

    private static Resolution applyModelSelection(
            String requested, String command, ChatConfig config, ChatSessionStateStore store,
            String sessionId, Path directory, Path modelCatalogStorePath) {
        ModelDiscovery.Result discovery = WebModelCatalog.discover(config);
        WebModelCatalog.Selection selection =
                WebModelCatalog.validate(config, requested, discovery, modelCatalogStorePath);
        if (selection == WebModelCatalog.Selection.UNKNOWN) {
            return new Resolution(Status.INVALID, command,
                    "Unknown model: '" + requested + "' is not in the provider's live model list or the last "
                            + "known good catalog. Use /model to list models; no state was changed.", null);
        }
        String canonical = WebModelCatalog.canonicalId(config, requested, discovery, modelCatalogStorePath);
        ChatSessionStateStore.SaveResult saved =
                store.updateModel(sessionId, directory, canonical);
        if (!saved.applied()) {
            return new Resolution(Status.INVALID, command,
                    "The model selection could not be persisted (missing session id or state directory); "
                            + "no durable change was made.", null);
        }
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        ObjectNode state = data.putObject("state");
        state.put("sessionId", sessionId);
        state.put("workingDirectory", directory == null
                ? "" : directory.toAbsolutePath().normalize().toString());
        state.put("model", canonical);
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Model selection saved for this session: " + canonical, null, data);
    }

    /**
     * Web {@code /model <vendor>} and {@code /model <vendor>:<model>} — the
     * vendor-switching mirror of the interactive picker's vendor page.
     *
     * <p>The bare vendor form lists that vendor's locally known models (the
     * recorded catalog for its wire provider) with the session's credential
     * posture surfaced honestly: vendors without a usable stored credential
     * are listed but marked unavailable instead of being hidden. The colon
     * form switches provider AND model in one step: the candidate mirrors the
     * interactive {@code buildModelProviderCandidate} (LLM settings carried,
     * cross-provider secrets/base URL discarded), fails closed on an unusable
     * credential, and persists provider+model durably for the session.</p>
     */
    private static Resolution applyVendorModelSelection(
            String requested, String command, ChatConfig config, ChatSessionStateStore store,
            String sessionId, Path directory) {
        int separator = requested.indexOf(':');
        String vendorPart = requested.substring(0, separator).trim();
        String modelPart = requested.substring(separator + 1).trim();
        String vendor = WebModelCatalog.canonicalVendor(config, vendorPart);
        if (vendor == null) {
            return new Resolution(Status.INVALID, command,
                    "Unknown vendor: '" + vendorPart + "' is not switchable here. "
                            + "Use /model to list vendors; no state was changed.", null);
        }
        if (modelPart.isEmpty()) {
            return vendorModelMenu(command, config, vendor);
        }
        VendorSwitch target = vendorSwitch(command, config, vendor, modelPart);
        if (target.refusal() != null) return target.refusal();
        String wireProvider = target.wireProvider();
        ChatConfig candidate = target.candidate();
        ModelDiscovery.Result discovery = target.discovery();
        ChatSessionStateStore.SaveResult saved =
                store.updateModel(sessionId, directory, wireProvider, modelPart);
        if (!saved.applied()) {
            return new Resolution(Status.INVALID, command,
                    "The vendor/model selection could not be persisted (missing session id or "
                            + "state directory); no durable change was made.", null);
        }
        // Answer with the NEW vendor's menu so the dialog reflects the switch.
        ObjectNode data = (ObjectNode) modelMenu(command, candidate, modelPart, discovery, null).data();
        ObjectNode state = data.putObject("state");
        state.put("sessionId", sessionId);
        state.put("workingDirectory", directory == null
                ? "" : directory.toAbsolutePath().normalize().toString());
        state.put("model", modelPart);
        state.put("provider", wireProvider);
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Provider and model saved for this session: " + vendor + " / " + modelPart
                        + (candidate.isClaudeCliNative() ? " (Claude Code login)" : ""),
                null, data);
    }

    /** The validated route a switch onto a vendor's model lands on, or why it was refused. */
    private record VendorSwitch(ChatConfig candidate, String wireProvider, ModelDiscovery.Result discovery,
                                Resolution refusal) {
        static VendorSwitch refused(Resolution refusal) { return new VendorSwitch(null, null, null, refusal); }
    }

    private static VendorSwitch vendorSwitch(String command, ChatConfig config, String vendor, String modelPart) {
        String wireProvider = WebModelCatalog.providerForVendor(config, vendor);
        if (wireProvider == null) {
            return VendorSwitch.refused(new Resolution(Status.INVALID, command,
                    "Vendor '" + vendor + "' has no configured provider route. "
                            + "Run /setup in the interactive CLI; no state was changed.", null));
        }
        // Build the candidate exactly like the interactive picker: carry LLM
        // settings, drop cross-provider secrets and base URL.
        ChatConfig candidate = WebModelCatalog.vendorCandidate(config, wireProvider, modelPart);
        if (candidate.isClaudeCliNative()) {
            LiveModelDiscovery.ClaudeCodeLogin login;
            try {
                login = LiveModelDiscovery.claudeCodeLogin(candidate.resolveClaudeCodeToken());
            } catch (ChatConfig.AuthenticationException unusable) {
                return VendorSwitch.refused(new Resolution(Status.INVALID, command, unusable.getMessage()
                        + " The current provider/model is still active.", null));
            }
            if (!login.loggedIn()) {
                return VendorSwitch.refused(new Resolution(Status.INVALID, command,
                        login.describe() + " To use an Anthropic API key instead, configure Anthropic's "
                                + "API-key route with /setup in the interactive CLI; "
                                + "the current provider/model is still active.", null));
            }
        }
        if (!candidate.isValid()) {
            return VendorSwitch.refused(new Resolution(Status.INVALID, command,
                    "No usable credential for vendor '" + vendor + "' (provider " + wireProvider
                            + "). Configure it with /setup in the interactive CLI; "
                            + "the current provider/model is still active.", null));
        }
        // The vendor's live catalog decides, as the interactive picker's model page does.
        ModelDiscovery.Result discovery = WebModelCatalog.discover(candidate);
        if (ModelCatalogSelection.authenticationBlocked(discovery)) {
            return VendorSwitch.refused(new Resolution(Status.INVALID, command,
                    ModelCatalogSelection.authenticationNotice(discovery, wireProvider)
                            + " The current provider/model is still active.", null));
        }
        if (ModelCatalogSelection.decisionFor(discovery, wireProvider, modelPart)
                == ModelCatalogSelection.SelectionDecision.UNKNOWN) {
            return VendorSwitch.refused(new Resolution(Status.INVALID, command,
                    "Unknown model: '" + modelPart + "' is not in " + vendor + "'s live model list or the "
                            + "last known good catalog; the current provider/model is still active.", null));
        }
        return new VendorSwitch(candidate, wireProvider, discovery, null);
    }

    /**
     * A standard vendor's models, browsed from a chat that may run elsewhere (a native framework);
     * null when {@code vendor} is not a standard vendor with a provider route.
     */
    public static ObjectNode standardVendorModels(ChatConfig base, String requestedVendor) {
        String vendor = WebModelCatalog.canonicalVendor(base, requestedVendor);
        String wireProvider = vendor == null ? null : WebModelCatalog.providerForVendor(base, vendor);
        return wireProvider == null ? null : vendorModelsData(base, vendor, wireProvider);
    }

    /**
     * A native chat switching to a standard vendor, like a vendor switch: validated exactly as
     * {@code /model vendor:model}, then pinned as the chat's route, so the next turn runs Kompile's own
     * harness on that vendor with the chat's transcript. {@code base} carries the folder's standard
     * settings and credentials.
     */
    public static Resolution switchToStandardVendor(String command, ChatConfig base, String requestedVendor,
                                                    String model, String sessionId, Path directory) {
        String vendor = WebModelCatalog.canonicalVendor(base, requestedVendor);
        if (vendor == null) {
            return new Resolution(Status.INVALID, command, "Unknown vendor: '" + requestedVendor
                    + "' is not switchable here. Use /model to list vendors; no state was changed.", null);
        }
        if (sessionId == null || sessionId.isBlank()) {
            return new Resolution(Status.INVALID, command, "Choose a chat to switch; no state was changed.", null);
        }
        VendorSwitch target = vendorSwitch(command, base, vendor, model);
        if (target.refusal() != null) return target.refusal();
        ChatConfig candidate = target.candidate();
        candidate.setChatMode("standard");
        try {
            candidate.bindSession(sessionId);
        } catch (IOException | RuntimeException e) {
            return new Resolution(Status.INVALID, command, "Could not switch this chat to " + vendor + ": "
                    + e.getMessage() + "; no state was changed.", null);
        }
        // An earlier web model override belonged to the previous route.
        if (!new ChatSessionStateStore().clearRoute(sessionId, directory).applied()) {
            return new Resolution(Status.INVALID, command, "Switched to " + vendor + ", but an earlier web model "
                    + "override could not be cleared while the session state is locked; switch again.", null);
        }
        ObjectNode data = (ObjectNode) modelMenu(command, candidate, model, target.discovery(), null).data();
        ObjectNode state = data.putObject("state");
        state.put("sessionId", sessionId);
        state.put("workingDirectory", directory == null ? "" : directory.toAbsolutePath().normalize().toString());
        state.put("model", model);
        state.put("provider", target.wireProvider());
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Switched this chat to " + vendor + " / " + model, null, data);
    }

    /** Local model listing for one vendor's wire provider (read-only). */
    private static Resolution vendorModelMenu(String command, ChatConfig config, String vendor) {
        String wireProvider = WebModelCatalog.providerForVendor(config, vendor);
        if (wireProvider == null) {
            return new Resolution(Status.INVALID, command,
                    "Vendor '" + vendor + "' has no configured provider route. "
                            + "Run /setup in the interactive CLI.", null);
        }
        ObjectNode data = vendorModelsData(config, vendor, wireProvider);
        ArrayNode models = (ArrayNode) data.get("models");
        String text = models.isEmpty()
                ? "No models listed for vendor '" + vendor + "'"
                        + (data.hasNonNull("note") ? ": " + data.get("note").asText() : ".")
                : "Models for vendor '" + vendor + "': select with /model " + vendor + ":<id>.";
        return new Resolution(Status.INTERACTION_REQUIRED, command, text, null, data);
    }

    /**
     * Model-section payload for the config snapshot: the current provider's
     * menu, or — when {@code vendor} is set — that vendor's locally known
     * models. Both shapes always carry the switchable vendor chips.
     */
    private static ObjectNode modelSection(ChatConfig config, String persistedModel,
                                           String vendor, ModelDiscovery.Result discovery) {
        if (vendor == null || vendor.isBlank()) {
            return (ObjectNode) modelMenu("/config", config, persistedModel, discovery, null).data();
        }
        // Browsing a native framework from a standard chat lists that framework's own live models.
        if (WebModelCatalog.frameworkVendor(config, vendor)) {
            JsonNode framework = HeadlessPassthroughRunner.frameworkModel("/config",
                    config == null ? new ChatConfig() : config.copy(), null, Path.of("."), vendor, "",
                    WebModelCatalog::discover).data();
            if (framework instanceof ObjectNode menu) return menu;
        }
        String wireProvider = WebModelCatalog.providerForVendor(config, vendor);
        if (wireProvider == null) {
            // Unknown vendor: fall back to the default menu; the dialog shows
            // the chips so the user can pick a valid one.
            return (ObjectNode) modelMenu("/config", config, persistedModel, discovery, null).data();
        }
        ObjectNode data = vendorModelsData(config, vendor, wireProvider);
        data.put("currentVendor", vendor);
        return data;
    }

    /** Shared vendor-scoped model payload (menu:model with vendor marker). */
    private static ObjectNode vendorModelsData(ChatConfig config, String vendor,
                                               String wireProvider) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "model");
        data.put("provider", wireProvider);
        data.put("vendor", vendor);
        data.put("currentModel", config == null ? null : config.getModel());
        // The vendor's live catalog for the route its selection runs on: the active
        // route when current, else the one a switch lands on (Anthropic: Claude Code).
        WebModelCatalog.Listing listing = WebModelCatalog.listing(
                WebModelCatalog.vendorCandidate(config, wireProvider, null), null);
        data.put("liveListingAvailable", listing.liveListingAvailable());
        List<ai.kompile.cli.main.models.LocalModelManagerService.RunningServer> warmLocalServers =
                "kompile-local".equalsIgnoreCase(wireProvider)
                        ? ai.kompile.cli.main.models.LocalModelManagerService.activeRunningServers(
                                ai.kompile.cli.common.KompileHome.homeDirectory().toPath())
                        : List.of();
        String note = listing.note();
        if ((note == null || note.isBlank()) && "kompile-local".equalsIgnoreCase(wireProvider)
                && !listing.entries().isEmpty()) {
            note = localModelRuntimeNote(config == null ? null : config.getModel(), warmLocalServers);
        }
        if (note != null && !note.isBlank()) data.put("note", note);
        ArrayNode models = data.putArray("models");
        for (WebModelCatalog.Entry entry : listing.entries()) {
            ObjectNode model = models.addObject();
            model.put("id", entry.id());
            if (isWarmLocalModel(entry.id(), warmLocalServers)) {
                model.put("display", entry.id() + " (loaded)");
            }
            if (entry.contextLimit() != null && entry.contextLimit() > 0) model.put("contextLimit", entry.contextLimit());
        }
        // Vendor chips ride along so the dialog can switch scope in place.
        WebModelCatalog.putVendors(data, config);
        return data;
    }

    static boolean isWarmLocalModel(
            String modelId,
            List<ai.kompile.cli.main.models.LocalModelManagerService.RunningServer> servers) {
        if (modelId == null || modelId.isBlank() || servers == null || servers.isEmpty()) {
            return false;
        }
        for (var server : servers) {
            if (server != null && server.modelId() != null
                    && server.modelId().equalsIgnoreCase(modelId.trim())) {
                return true;
            }
        }
        return false;
    }

    static String localModelRuntimeNote(
            String currentModel,
            List<ai.kompile.cli.main.models.LocalModelManagerService.RunningServer> servers) {
        if (servers != null && !servers.isEmpty()) {
            if (isWarmLocalModel(currentModel, servers)) {
                return "Loaded in memory — ready for fast replies";
            }
            String loadedId = servers.get(0).modelId();
            if (loadedId != null && !loadedId.isBlank()) {
                return "On disk (" + loadedId + " currently loaded) — switches on first message";
            }
        }
        return "On disk — loads into memory on first message";
    }

    private static Resolution model(String prompt, WebChatInput input) {
        return new Resolution(Status.MODEL_INPUT, "", "", input.supplementalContext().isBlank() ? prompt
                : prompt + "\n\n<supplemental_context>\n" + input.supplementalContext() + "\n</supplemental_context>");
    }

    // ========================================================================
    // Web /continue: the auto-reply configuration is project-global file-backed
    // state (.kompile/chat-continue.json), so every edit persists through the
    // SAME ContinueManager the interactive CLI uses. The firing itself —
    // scanning a finished assistant turn and dispatching the auto-reply — is
    // a live-session behavior and stays there; web edits just configure it.
    // ========================================================================

    private static Resolution resolveContinueCommand(
            String argumentRegion, String command, Path directory) {
        Path workDir = directory == null ? Path.of(".") : directory;
        ContinueManager manager = new ContinueManager(JsonUtils.standardMapper(), workDir);
        String rest = stripQuotes(argumentRegion == null ? "" : argumentRegion.strip());
        String text = manager.handleCommand(rest);
        ObjectNode data = continueSnapshot(manager);
        return new Resolution(Status.INTERACTION_REQUIRED, command, text, null, data);
    }

    /**
     * Web {@code /continue-trigger}: the trigger-focused view of the same project-global
     * config. Delegates to {@link ContinueManager#triggerCommand} so the web dialog and
     * the CLI edit one store and report one set of triggers.
     */
    private static Resolution resolveContinueTriggerCommand(
            String argumentRegion, String command, Path directory) {
        Path workDir = directory == null ? Path.of(".") : directory;
        ContinueManager manager = new ContinueManager(JsonUtils.standardMapper(), workDir);
        String rest = stripQuotes(argumentRegion == null ? "" : argumentRegion.strip());
        String text = manager.triggerCommand(rest);
        ObjectNode data = continueSnapshot(manager);
        data.put("menu", "continue-trigger");
        return new Resolution(Status.INTERACTION_REQUIRED, command, text, null, data);
    }

    /** Structured /continue payload for the web dialog. */
    private static ObjectNode continueSnapshot(ContinueManager manager) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "continue");
        data.put("enabled", manager.isEnabled());
        data.put("reply", manager.reply());
        ArrayNode keywords = data.putArray("keywords");
        for (String keyword : manager.effectiveKeywords()) {
            keywords.addObject().put("keyword", keyword);
        }
        return data;
    }

    // ========================================================================
    // Web /judge and /judge-global: the durable, cross-process parts of judge
    // control are file-backed, so web edits land in the same state the live
    // CLI reads. The GLOBAL master switch persists in the harness config;
    // guidance persists per session under ~/.kompile/sessions (addressed by
    // the web session id, exactly what the live session resolves to).
    // Live-session-only controls (one-shot override, command approvals,
    // restart, agent switch, judgements) report honestly and change nothing.
    // ========================================================================

    private static Resolution resolveJudgeCommand(
            String name, String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory) {
        boolean globalForm = "judge-global".equals(name);
        Path workDir = directory == null ? Path.of(".") : directory;
        String rest = stripQuotes(argumentRegion == null ? "" : argumentRegion.strip());
        String[] parts = rest.split("\\s+", 2);
        String sub = rest.isBlank() ? "" : parts[0].toLowerCase(java.util.Locale.ROOT);
        String subRest = parts.length > 1 ? parts[1].strip() : "";

        if (globalForm) {
            return resolveJudgeGlobal(sub, subRest, command, workDir);
        }
        // /judge <sub> ...
        return switch (sub) {
            case "", "status", "show" -> judgeStatus(input, store, workDir);
            case "global" -> resolveJudgeGlobal(
                    subRest.split("\\s+", 2)[0].toLowerCase(java.util.Locale.ROOT),
                    subRest.contains(" ") ? subRest.split("\\s+", 2)[1].strip() : "",
                    command, workDir);
            case "feedback", "guidance" -> resolveJudgeFeedback(subRest, input, command);
            case "cost" -> new Resolution(Status.COMPLETED, command,
                    UsageCostCommand.judgeChatReport(subRest, workDir, input.sessionId()), null);
            case "memory" -> resolveJudgeMemory(subRest.toLowerCase(java.util.Locale.ROOT), command, workDir);
            case "on", "enable", "resume", "off", "disable", "pause",
                 "override", "bypass", "allow-next", "approve",
                 "judgements", "history", "restart", "agent", "chat", "talk",
                 "init", "setup", "config", "rules", "reload", "delete", "remove",
                 "run", "start", "launch", "workflow", "direction", "policy" ->
                new Resolution(Status.LIVE_SESSION_REQUIRED, command,
                        "/judge " + sub + " drives live-session judge state and is not "
                                + "available over web input; no state was changed. Use /judge "
                                + "status, /judge global on|off, or /judge feedback <text>.",
                        null, judgeData(input, store, workDir));
            default -> new Resolution(Status.INVALID, command,
                    "Unknown /judge subcommand: " + sub + ". Use /judge status, "
                            + "/judge global on|off, or /judge feedback <text>.", null,
                            judgeData(input, store, workDir));
        };
    }

    /** Global judge master switch — file-backed harness config, safe headlessly. */
    private static Resolution resolveJudgeGlobal(
            String sub, String rest, String command, Path workDir) {
        ai.kompile.cli.main.chat.harness.HarnessConfig config =
                ai.kompile.cli.main.chat.harness.HarnessConfig.load();
        switch (sub) {
            case "", "status", "show" -> {
                ObjectNode data = judgeGlobalData(config);
                return new Resolution(Status.INTERACTION_REQUIRED, command,
                        "Judge global setting: " + (config.isJudgeGlobalEnabled() ? "enabled" : "disabled"),
                        null, data);
            }
            case "on", "enable" -> config.setJudgeGlobalEnabled(true);
            case "off", "disable" -> config.setJudgeGlobalEnabled(false);
            default -> {
                return new Resolution(Status.INVALID, command,
                        "Usage: /judge global [on|off|status]", null,
                        judgeGlobalData(config));
            }
        }
        config.save();
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Judge " + (config.isJudgeGlobalEnabled() ? "enabled" : "disabled")
                        + " globally (persists for every session).",
                null, judgeGlobalData(config));
    }

    /**
     * Memory-before-response mandate: a project-config flag read at every turn end, so it is
     * safe headlessly and takes effect on the running session's next turn.
     */
    private static Resolution resolveJudgeMemory(String sub, String command, Path workDir) {
        Path wd = workDir.toAbsolutePath().normalize();
        switch (sub) {
            case "", "status", "show" -> { }
            case "on", "enable", "off", "disable" -> {
                ai.kompile.cli.main.chat.enforcer.EnforcerConfig config =
                        ai.kompile.cli.main.chat.enforcer.EnforcerConfig.load(wd);
                if (config == null) {
                    if (ai.kompile.cli.main.chat.enforcer.EnforcerConfig.exists(wd)) {
                        return new Resolution(Status.INVALID, command,
                                "The project's enforcer config could not be read; no state was changed.",
                                null, judgeMemoryData(wd));
                    }
                    config = new ai.kompile.cli.main.chat.enforcer.EnforcerConfig();
                }
                config.setMemoryBeforeResponse("on".equals(sub) || "enable".equals(sub));
                try {
                    config.save(wd);
                } catch (java.io.IOException e) {
                    return new Resolution(Status.INVALID, command,
                            "Could not save the memory mandate setting: " + e.getMessage(),
                            null, judgeMemoryData(wd));
                }
            }
            default -> {
                return new Resolution(Status.INVALID, command,
                        "Usage: /judge memory [on|off|status]", null, judgeMemoryData(wd));
            }
        }
        boolean enabled = ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate.Settings.load(wd).enabled();
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                enabled ? "Memory mandate ON: every response must follow a memory call."
                        : "Memory mandate OFF for this project.",
                null, judgeMemoryData(wd));
    }

    private static ObjectNode judgeMemoryData(Path workDir) {
        ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate.Settings settings =
                ai.kompile.cli.main.chat.enforcer.MemoryResponseMandate.Settings.load(workDir);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "judge");
        data.put("judgeScope", "memory");
        data.put("memoryBeforeResponse", settings.enabled());
        data.put("maxCorrections", settings.maxCorrections());
        return data;
    }

    private static ObjectNode judgeGlobalData(
            ai.kompile.cli.main.chat.harness.HarnessConfig config) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "judge");
        data.put("judgeScope", "global");
        data.put("globalEnabled", config.isJudgeGlobalEnabled());
        return data;
    }

    /** Session judge posture: global switch + this session's durable guidance. */
    private static Resolution judgeStatus(WebChatInput input, ChatSessionStateStore store,
                                          Path workDir) {
        ai.kompile.cli.main.chat.harness.HarnessConfig config =
                ai.kompile.cli.main.chat.harness.HarnessConfig.load();
        return new Resolution(Status.INTERACTION_REQUIRED, "/judge",
                "Judge global: " + (config.isJudgeGlobalEnabled() ? "enabled" : "disabled"),
                null, judgeData(input, store, workDir));
    }

    private static ObjectNode judgeData(WebChatInput input, ChatSessionStateStore store,
                                        Path workDir) {
        ai.kompile.cli.main.chat.harness.HarnessConfig config =
                ai.kompile.cli.main.chat.harness.HarnessConfig.load();
        ObjectNode data = judgeGlobalData(config);
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();
        if (sessionId != null) {
            var control = ai.kompile.cli.main.chat.enforcer.JudgeControl.load(sessionId);
            data.put("sessionEnabled", control.isEnabled());
            data.put("guidance", control.getGuidance());
            data.put("overrideArmed", control.isOverrideNextSet());
        }
        return data;
    }

    /** Durable per-session guidance — the same file the live CLI reads. */
    private static Resolution resolveJudgeFeedback(
            String text, WebChatInput input, String command) {
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();
        if (sessionId == null) {
            return new Resolution(Status.INVALID, command,
                    "Judge feedback needs a session id; no state was changed.", null);
        }
        var control = ai.kompile.cli.main.chat.enforcer.JudgeControl.load(sessionId);
        if (text.isBlank()) {
            return new Resolution(Status.INTERACTION_REQUIRED, command,
                    control.hasGuidance()
                            ? "Current guidance: " + control.getGuidance()
                            : "No judge guidance set. Use /judge feedback <text> to correct the judge.",
                    null, judgeData(input, null, Path.of(".")));
        }
        if ("clear".equalsIgnoreCase(text) || "none".equalsIgnoreCase(text)
                || "off".equalsIgnoreCase(text)) {
            control.clearGuidance();
        } else {
            control.setGuidance(text);
        }
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                control.hasGuidance()
                        ? "Judge guidance saved — injected into every future judge prompt."
                        : "Judge guidance cleared.",
                null, judgeData(input, null, Path.of(".")));
    }

    // ========================================================================
    // Session insights (insightsQuery=true): the panel the terminal's dashboard
    // area shows — this session's judge flags, tool calls and latency, latest
    // test result and crawls — for the web chat's insights drawer, which asks
    // between runs. Read-only, and never a model turn.
    // ========================================================================

    private static Resolution insightsSnapshot(WebChatInput input, Path directory) {
        if (input.insightsTopic() != null) return insightsReport(input, directory);
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();
        if (sessionId == null) {
            return new Resolution(Status.INVALID, "/insights", "Session insights need a session id.", null);
        }
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "insights");
        data.put("sessionId", sessionId);
        String text;
        try {
            ObjectNode panel = SessionInsightsPanel.snapshot(directory == null ? Path.of(".") : directory,
                    sessionId);
            data.put("available", true);
            data.setAll(panel);
            List<String> lines = new ArrayList<>();
            panel.path("lines").forEach(line -> lines.add(line.asText()));
            text = String.join("\n", lines);
        } catch (Exception e) {
            String reason = e.getMessage() == null || e.getMessage().isBlank()
                    ? e.getClass().getSimpleName() : e.getMessage();
            text = "Session insights could not be read: " + reason;
            data.put("available", false);
            data.put("status", text);
        }
        return new Resolution(Status.COMPLETED, "/insights", text, null, data);
    }

    /**
     * One topic's report (insightsTopic set): what the {@code insights} tool answers, over every
     * session, for the chat app's insights page. The page reads judge, tool and test data itself
     * and asks here for what only the CLI reads, such as the project's crawls. A web run is
     * project-local, so are the crawls and graphs read here.
     */
    private static Resolution insightsReport(WebChatInput input, Path directory) {
        InsightsConfig config = InsightsConfig.load();
        InsightReport report;
        try {
            report = new InsightsTool().newInsights(directory == null ? Path.of(".") : directory, config)
                    .answer(InsightsQuery.parse(input.insightsTopic(), input.insightsQuestion(), List.of(),
                            Instant.now(), ZoneId.systemDefault(), config.getDefaultWindowDays()));
        } catch (IllegalArgumentException unknownTopic) {
            return new Resolution(Status.INVALID, "/insights", unknownTopic.getMessage(), null);
        } catch (IOException e) {
            String text = "Could not read insights data: "
                    + (e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage());
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("menu", "insights");
            data.put("topic", input.insightsTopic());
            data.put("available", false);
            data.put("status", text);
            return new Resolution(Status.COMPLETED, "/insights", text, null, data);
        }
        String text = config.appendWarning(report.getText());
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "insights");
        data.put("topic", report.getTopic());
        data.put("available", true);
        data.put("headline", report.getHeadline());
        data.put("text", text);
        if (report.getChart() != null) data.set("chart", report.getChart());
        if (report.getUsage() != null) data.set("usage", report.getUsage());
        return new Resolution(Status.COMPLETED, "/insights", text, null, data);
    }

    // ========================================================================
    // Headless session-configuration snapshot (configQuery=true): one outcome
    // carrying every config menu — model / role / fast / reminders (session +
    // project) / loops (session + project) / queue — so the web dialog populates
    // from a single quiet CLI invocation with zero chat messages. Read-only:
    // it never mutates state; the individual commands remain the write path.
    // ========================================================================

    private static Resolution configSnapshot(WebChatInput input, ChatSessionStateStore store,
                                             Path directory, Supplier<ChatConfig> configOverride,
                                             Path modelCatalogStorePath, RunPermissions permissions) {
        Path workDir = directory == null ? Path.of(".") : directory;
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();
        ChatConfig config = sessionConfig(configOverride != null ? configOverride.get()
                : ChatConfig.loadOrFromEnv(workDir), store, sessionId, workDir);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "config");
        if (sessionId != null) data.put("sessionId", sessionId);
        // modelVendor scopes the model section to one vendor's models (quiet
        // vendor browsing in the web dialog); the vendor chips themselves are
        // always included so the dialog can switch scope without a dispatch.
        String modelVendor = input.modelVendor() == null || input.modelVendor().isBlank()
                ? null : input.modelVendor();
        // One live discovery for the session's route feeds both the model and
        // thinking sections, as the terminal picker's model page does.
        boolean passthrough = config != null && "passthrough".equalsIgnoreCase(config.getChatMode())
                && config.getPassthroughAgent() != null && !config.getPassthroughAgent().isBlank();
        ModelDiscovery.Result discovery = WebModelCatalog.discover(config);
        data.set("model", passthrough
                ? HeadlessPassthroughRunner.configModelSection(config, sessionId, workDir, modelVendor, discovery)
                : modelSection(config, sessionId == null ? null
                        : store.loadModel(sessionId, workDir), modelVendor, discovery));
        ObjectNode modelSectionData = (ObjectNode) data.get("model");
        if (modelVendor != null) modelSectionData.put("vendor", modelVendor);
        RoleManager roleManager = new RoleManager(workDir);
        data.set("role", roleMenu("/config", store, sessionId, workDir, roleManager).data());
        data.set("fast", fastSnapshot(config));
        data.set("ultracode", ultracodeSnapshot(config));
        data.set("thinking", passthrough
                ? HeadlessPassthroughRunner.nativeThinking(config, discovery)
                : thinkingSnapshot(config, discovery));
        try {
            data.set("subagents", WebHarnessSettings.subagents());
        } catch (java.io.IOException invalidPolicy) {
            data.putObject("subagents").put("menu", "subagent-config")
                    .put("error", "Subagent configuration could not be read; no default policy was substituted.");
        }
        try {
            data.set("processEnforcer", WebHarnessSettings.processEnforcer());
        } catch (java.io.IOException invalidPolicy) {
            data.putObject("processEnforcer").put("menu", "process-enforcer")
                    .put("error", "Process enforcer configuration could not be read; no default policy was substituted.");
        }
        try {
            data.set("buildEnforcer", WebHarnessSettings.buildEnforcer());
        } catch (java.io.IOException invalidPolicy) {
            data.putObject("buildEnforcer").put("menu", "build-enforcer")
                    .put("error", "Build enforcer configuration could not be read; no default policy was substituted.");
        }
        try {
            data.set("durableSubagents", new WebDurableSubagents().list(workDir,
                    durablePrincipal(sessionId, workDir, permissions, store, configOverride)));
        } catch (Exception denied) {
            data.putObject("durableSubagents").put("menu", "durable-subagents").put("action", "list")
                    .put("error", "Durable child discovery is unavailable to the current principal.").putArray("children");
        }
        data.set("failover", WebHarnessSettings.failover(sessionId, workDir));
        ReminderManager sessionReminders = new ReminderManager(JsonUtils.standardMapper(),
                sessionId == null ? "unknown-session" : sessionId, workDir);
        data.set("reminders", reminderSnapshot(ReminderManager.Scope.SESSION, sessionReminders));
        data.set("continue", continueSnapshot(
                new ContinueManager(JsonUtils.standardMapper(), workDir)));
        ReminderManager projectReminders = new ReminderManager(JsonUtils.standardMapper(), null, workDir);
        data.set("remindersGlobal", reminderSnapshot(ReminderManager.Scope.PROJECT, projectReminders));
        java.nio.file.Path sessionLoopFile = ScheduledLoopManager.stateFileForSession(
                sessionId == null ? "unknown-session" : sessionId);
        data.set("loops", loopSnapshotJson(sessionLoopFile, "session"));
        data.set("loopsGlobal", loopSnapshotJson(ScheduledLoopManager.stateFileForProject(workDir), "project"));
        MessageQueue queue = new MessageQueue(sessionId == null ? "unknown-session" : sessionId);
        ObjectNode queueData = JsonUtils.standardMapper().createObjectNode();
        queueData.put("menu", "queue");
        queueData.put("scope", "session");
        queueData.set("queued", refreshedEntries(queue));
        data.set("queue", queueData);
        data.set("judge", judgeData(input, store, workDir));
        ToolContext principal = durablePrincipal(sessionId, workDir, permissions, store, configOverride);
        boolean manage = managementAllowed(workDir, permissions, configOverride);
        try { data.set("permissions", WebPermissionSettings.snapshot(principal, manage)); }
        catch (Exception refused) { data.putObject("permissions").put("menu", "permissions").put("canManage", false)
                .put("error", "Permission settings are unavailable to this principal or session."); }
        try { data.set("hooks", WebHooksSettings.snapshot(principal, manage)); }
        catch (Exception refused) { data.putObject("hooks").put("menu", "hooks").put("canManage", false)
                .put("error", "Hook settings could not be read safely."); }
        StringBuilder text = new StringBuilder("Session configuration snapshot loaded.");
        if (sessionId != null) text.append(" Session: ").append(sessionId);
        return new Resolution(Status.INTERACTION_REQUIRED, "/config", text.toString(), null, data);
    }

    /** Read-only reminders payload for the snapshot ({@code list} never mutates). */
    private static ObjectNode reminderSnapshot(ReminderManager.Scope scope, ReminderManager reminders) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "reminders");
        data.put("scope", scope == ReminderManager.Scope.PROJECT ? "project" : "session");
        ArrayNode entries = data.putArray("reminders");
        try {
            for (String text : reminders.list(scope)) {
                entries.addObject().put("text", text);
            }
        } catch (java.io.IOException error) {
            // A read failure yields an empty section rather than failing the
            // whole snapshot; the individual commands surface the real error.
        }
        return data;
    }

    /** Read-only loops payload for the snapshot (list-only manager, firing throws). */
    private static ObjectNode loopSnapshotJson(java.nio.file.Path stateFile, String scope) {
        ScheduledLoopManager loops = new ScheduledLoopManager(prompt -> {
            throw new IllegalStateException(
                    "Loop firing requires a live chat process; this manager only persists edits");
        }, stateFile);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "loops");
        data.put("scope", scope);
        ArrayNode entries = data.putArray("loops");
        for (ScheduledLoopManager.ScheduledLoop loop : loops.list()) {
            entries.add(loopSnapshot(loop));
        }
        return data;
    }

    // ========================================================================
    // Web /role: the bare form returns the current selection and the role menu;
    // /role <name> validates against the same RoleManager roster the interactive
    // CLI uses, /role '' (or "none"/"default") clears the selection. The choice
    // is persisted durably per session id + working directory, mirroring /model.
    // ========================================================================

    /** Validation outcome for an explicit /role selection. */
    enum RoleSelection { KNOWN, CLEARED, UNKNOWN }

    static RoleSelection validateRole(RoleManager roleManager, String requested) {
        String candidate = requested == null ? "" : requested.trim();
        if (candidate.isEmpty() || "none".equalsIgnoreCase(candidate)
                || "default".equalsIgnoreCase(candidate)) {
            return RoleSelection.CLEARED;
        }
        return canonicalRoleName(roleManager, candidate) != null
                ? RoleSelection.KNOWN : RoleSelection.UNKNOWN;
    }

    private static Resolution resolveRoleCommand(
            String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory) {
        Path workDir = directory == null ? Path.of(".") : directory;
        // Quotes survive verbatim over web input (no shell strips them): /role ''
        // must clear the selection rather than validate a two-quote role name.
        // Only a genuinely absent argument opens the menu; an argument that is
        // empty after quote-stripping (or none/default) is an explicit clear.
        String raw = argumentRegion == null ? "" : argumentRegion.strip();
        String rest = stripQuotes(raw);
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();
        RoleManager roleManager = new RoleManager(workDir);
        if (raw.isEmpty()) {
            return roleMenu(command, store, sessionId, workDir, roleManager);
        }
        return applyRoleSelection(rest, command, store, sessionId, workDir, roleManager);
    }

    /** Strip one surrounding pair of single or double quotes, if present. */
    private static String stripQuotes(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '\'' && last == '\'') || (first == '"' && last == '"')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    private static Resolution roleMenu(String command, ChatSessionStateStore store,
                                       String sessionId, Path directory, RoleManager roleManager) {
        String persisted = sessionId == null ? null : store.loadRole(sessionId, directory);
        List<RoleConfig> roles = new ArrayList<>(roleManager.getAllRoles());
        roles.sort(Comparator.comparing(RoleConfig::getName, String.CASE_INSENSITIVE_ORDER));
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "role");
        if (persisted != null) {
            data.put("currentRole", persisted);
        }
        ArrayNode entries = data.putArray("roles");
        for (RoleConfig role : roles) {
            ObjectNode entry = entries.addObject();
            entry.put("name", role.getName());
            if (role.getDisplayName() != null && !role.getDisplayName().isBlank()
                    && !role.getDisplayName().equals(role.getName())) {
                entry.put("display", role.getDisplayName());
            }
            if (role.getDescription() != null && !role.getDescription().isBlank()) {
                entry.put("description", role.getDescription());
            }
            if (role.getCategory() != null && !role.getCategory().isBlank()) {
                entry.put("category", role.getCategory());
            }
            if (persisted != null && persisted.equalsIgnoreCase(role.getName())) {
                entry.put("current", true);
            }
        }
        StringBuilder text = new StringBuilder(roles.isEmpty()
                ? "No roles are installed (built-in or custom)."
                : "Available roles:");
        for (RoleConfig role : roles) {
            text.append("\n  ")
                    .append(persisted != null && persisted.equalsIgnoreCase(role.getName()) ? "* " : "  ")
                    .append(role.getName());
            if (role.getDisplayName() != null && !role.getDisplayName().isBlank()
                    && !role.getDisplayName().equals(role.getName())) {
                text.append(" — ").append(role.getDisplayName());
            }
        }
        text.append("\nSelect with: /role <name>; /role '' clears the selection (default persona).");
        return new Resolution(Status.INTERACTION_REQUIRED, command, text.toString(), null, data);
    }

    private static Resolution applyRoleSelection(
            String requested, String command, ChatSessionStateStore store,
            String sessionId, Path directory, RoleManager roleManager) {
        RoleSelection selection = validateRole(roleManager, requested);
        if (selection == RoleSelection.UNKNOWN) {
            return new Resolution(Status.INVALID, command,
                    "Unknown role: '" + requested + "' is not in the role roster. "
                            + "Use /role to list available roles; no state was changed.", null);
        }
        boolean clearing = selection == RoleSelection.CLEARED;
        String canonical = clearing ? "" : canonicalRoleName(roleManager, requested.trim());
        ChatSessionStateStore.SaveResult saved = store.updateRole(sessionId, directory, canonical);
        if (!saved.applied()) {
            return new Resolution(Status.INVALID, command,
                    "The role selection could not be persisted (missing session id or state directory); "
                            + "no durable change was made.", null);
        }
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        ObjectNode state = data.putObject("state");
        state.put("sessionId", sessionId);
        state.put("workingDirectory", directory == null
                ? "" : directory.toAbsolutePath().normalize().toString());
        if (clearing) {
            data.put("cleared", true);
            state.put("role", "");
        } else {
            state.put("role", canonical);
        }
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                clearing
                        ? "Role selection cleared for this session; the default persona applies."
                        : "Role selection saved for this session: " + canonical,
                null, data);
    }

    /**
     * Records where a web chat runs now in the chat list ("claude / opus", "anthropic / claude-sonnet-4-5").
     * Best effort: a chat list that cannot be updated never fails the turn that changed the route.
     */
    public static void publishRoute(String sessionId, Path directory) {
        if (sessionId == null || sessionId.isBlank() || directory == null) return;
        try {
            String label = routeLabel(effectiveSessionConfig(sessionId, directory));
            if (label != null) new ai.kompile.cli.common.ChatWorkspaceStore().recordRoute(directory, sessionId, label);
        } catch (IOException | RuntimeException e) {
            System.err.println("Could not update this chat's route in the chat list: " + e.getMessage());
        }
    }

    static String routeLabel(ChatConfig config) {
        if (config == null) return null;
        String vendor = switch (config.getChatMode() == null ? "standard" : config.getChatMode()) {
            case "passthrough" -> config.getPassthroughAgent();
            case "workflow" -> "workflow";
            default -> SetupWizard.vendorForProvider(config.getProvider());
        };
        if (vendor == null || vendor.isBlank()) return null;
        String model = config.getModel();
        return model == null || model.isBlank() || "workflow".equals(vendor) ? vendor : vendor + " / " + model;
    }

    /** The route the session's next turn runs: its pinned config (else the folder's) plus the web overrides. */
    public static ChatConfig effectiveSessionConfig(String sessionId, Path directory) {
        return sessionConfig(ChatConfig.loadOrFromEnv(directory), new ChatSessionStateStore(), sessionId, directory);
    }

    /** The route this chat's next run takes, for reports that name or wire it; null when unresolvable. */
    private static ChatConfig routeConfig(WebChatInput input, ChatSessionStateStore store, Path directory,
                                          Supplier<ChatConfig> configOverride) {
        if (directory == null) return null;
        try {
            return sessionConfig(configOverride != null ? configOverride.get() : ChatConfig.loadOrFromEnv(directory),
                    store, input.sessionId(), directory);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Effective non-secret settings after the durable web model/effort overrides. */
    private static ChatConfig sessionConfig(ChatConfig configured, ChatSessionStateStore store,
                                            String sessionId, Path directory) {
        ChatConfig pinned = sessionId == null || sessionId.isBlank() ? null : ChatConfig.loadSession(sessionId);
        if (pinned != null) configured = pinned;
        if (configured == null) return null;
        ChatConfig config = configured.copy();
        // Native passthrough chats store their agent/model/effort on the session config itself,
        // never in the standard ChatSessionStateStore overrides.
        if ("passthrough".equalsIgnoreCase(config.getChatMode())) return config;
        ChatSessionStateStore.SessionState state = store.load(sessionId, directory);
        if (state != null) {
            if (state.provider() != null && !state.provider().isBlank()
                    && !state.provider().equalsIgnoreCase(config.getProvider())) {
                config.setProvider(state.provider());
                config.setApiKey(null);
                config.setBaseUrl(null);
                config.setAuthenticationMethod(ChatConfig.authenticationMethodAfterProviderSwitch(state.provider()));
            }
            if (state.model() != null && !state.model().isBlank()) config.setModel(state.model());
            if (state.thinking() != null) {
                // Already validated against the route's live models when /thinking saved it, and
                // /model clears it on a model change. Re-checking here without that live list would
                // drop every effort level only the live metadata offers.
                config.setThinking(state.thinking().isBlank() ? null : state.thinking());
            } else if (!java.util.Objects.equals(config.getProvider(), configured.getProvider())
                    || !java.util.Objects.equals(config.getModel(), configured.getModel())) {
                config.setThinking(SetupWizard.compatibleThinking(
                        config.getProvider(), config.getModel(), config.getThinking(), null));
            }
        }
        return config;
    }

    /** Thinking choices from the live model metadata, like the terminal's /thinking picker. */
    private static ObjectNode thinkingSnapshot(ChatConfig config, ModelDiscovery.Result discovery) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "thinking");
        data.put("currentThinking", config == null || config.getThinking() == null ? "" : config.getThinking());
        data.put("provider", config == null ? "" : config.getProvider());
        data.put("model", config == null ? "" : config.getModel());
        List<SetupWizard.ThinkingOption> options = config == null ? List.of()
                : SetupWizard.thinkingOptions(config.getProvider(), config.getModel(), null, config, discovery);
        data.put("supported", options.size() > 1);
        ArrayNode entries = data.putArray("thinkingOptions");
        for (SetupWizard.ThinkingOption option : options) {
            ObjectNode entry = entries.addObject();
            entry.put("value", option.value());
            entry.put("label", option.label());
        }
        if (config != null && config.useUltracode()) {
            data.put("note", "Ultracode overrides the selected effort while enabled.");
        }
        return data;
    }

    private static Resolution resolveThinkingCommand(String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory, Supplier<ChatConfig> configOverride) {
        Path workDir = directory == null ? Path.of(".") : directory;
        ChatConfig config = sessionConfig(configOverride != null ? configOverride.get()
                : ChatConfig.loadOrFromEnv(workDir), store, input.sessionId(), workDir);
        ModelDiscovery.Result discovery = WebModelCatalog.discover(config);
        ObjectNode data = thinkingSnapshot(config, discovery);
        String requested = argumentRegion == null ? "" : argumentRegion.strip();
        if (requested.isEmpty() || "status".equalsIgnoreCase(requested)) {
            return new Resolution(Status.INTERACTION_REQUIRED, command,
                    "Thinking/effort: " + (config == null || config.getThinking() == null
                            ? "provider/model default" : config.getThinking())
                            + ". Select with /thinking <value> or /thinking default.", null, data);
        }
        String value = "default".equalsIgnoreCase(requested) ? "" : requested;
        String canonical = null;
        for (JsonNode option : data.path("thinkingOptions")) {
            if (option.path("value").asText().equalsIgnoreCase(value)) canonical = option.path("value").asText();
        }
        if (config == null || (!value.isEmpty() && canonical == null)) {
            return new Resolution(Status.INVALID, command,
                    "Unsupported thinking/effort selection for the current provider/model; no state was changed.", null);
        }
        if (value.isEmpty()) canonical = "";
        ChatSessionStateStore.SaveResult saved = store.updateThinking(input.sessionId(), workDir, canonical);
        if (!saved.applied()) {
            return new Resolution(Status.INVALID, command,
                    "Thinking/effort could not be persisted; no durable change was made.", null);
        }
        config.setThinking(canonical);
        data = thinkingSnapshot(config, discovery);
        data.putObject("state").put("thinking", canonical);
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Thinking/effort saved for this session: " + (canonical.isEmpty() ? "provider/model default" : canonical),
                null, data);
    }

    // ========================================================================
    // Web /fast: the bare form reports the current fast-mode preference and
    // eligibility; /fast on|off validates against the same provider capability
    // table the interactive /fast uses and persists the toggle into the chat
    // configuration (the same saveLoadedOrGlobal path as the CLI).
    // ========================================================================

    private static Resolution resolveFastCommand(
            String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory, Supplier<ChatConfig> configOverride) {
        Path workDir = directory == null ? Path.of(".") : directory;
        String rest = (argumentRegion == null ? "" : argumentRegion).strip().toLowerCase(Locale.ROOT);
        ChatConfig config = configOverride != null ? configOverride.get()
                : ChatConfig.loadOrFromEnv(workDir);
        if (!"on".equals(rest) && !"off".equals(rest) && !"status".equals(rest) && !rest.isEmpty()) {
            return new Resolution(Status.INVALID, command,
                    "Usage: /fast [on|off|status] (bare /fast reports the current state). "
                            + "No state was changed.", null);
        }
        // No configuration at all has nothing to clear either; "off" would otherwise dereference null.
        if (config == null || (!"off".equals(rest) && !config.supportsFastMode())) {
            return new Resolution(Status.INVALID, command,
                    "Fast mode is not supported for the configured provider/model. Use /model first; "
                            + "no state was changed.", null);
        }
        boolean turningOn = "on".equals(rest) || (rest.isEmpty() && config.isFastMode());
        if (!"status".equals(rest)) {
            config.setFastMode(turningOn);
            try {
                config.saveLoadedOrGlobal();
            } catch (java.io.IOException error) {
                return new Resolution(Status.INVALID, command,
                        "Fast mode could not be persisted: " + error.getMessage()
                                + "; no durable change was made.", null);
            }
        }
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Fast mode " + (config.isFastMode() ? "ON (requested)" : "OFF")
                        + " — applies to subsequent requests; reasoning effort is unchanged.",
                null, fastSnapshot(config));
    }

    /** Structured fast-mode payload shared by the /fast command and the config snapshot. */
    private static ObjectNode fastSnapshot(ChatConfig config) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "fast");
        data.put("fastMode", config != null && config.isFastMode());
        data.put("supported", config != null && config.supportsFastMode());
        data.put("provider", config == null || config.getProvider() == null ? "" : config.getProvider());
        data.put("model", config == null || config.getModel() == null ? "" : config.getModel());
        String notice = config == null ? null : config.fastModeCapabilities().notice();
        if (notice != null && !notice.isBlank()) {
            data.put("note", notice);
        }
        return data;
    }

    /**
     * Web /ultracode: same shape and persistence as /fast, gated on the Claude
     * Code route. Web input never runs live model discovery, so per-model
     * eligibility is stated rather than verified.
     */
    private static Resolution resolveUltracodeCommand(
            String argumentRegion, String command, Path directory, Supplier<ChatConfig> configOverride) {
        Path workDir = directory == null ? Path.of(".") : directory;
        String rest = (argumentRegion == null ? "" : argumentRegion).strip().toLowerCase(Locale.ROOT);
        ChatConfig config = configOverride != null ? configOverride.get()
                : ChatConfig.loadOrFromEnv(workDir);
        if (!"on".equals(rest) && !"off".equals(rest) && !"status".equals(rest) && !rest.isEmpty()) {
            return new Resolution(Status.INVALID, command,
                    "Usage: /ultracode [on|off|status] (bare /ultracode reports the current state). "
                            + "No state was changed.", null);
        }
        if (config == null || (!"off".equals(rest) && !config.supportsUltracode())) {
            return new Resolution(Status.INVALID, command,
                    "Ultracode is only available on the Claude Code route (Anthropic signed in through "
                            + "Claude Code). Use /model first; no state was changed.", null);
        }
        boolean turningOn = "on".equals(rest) || (rest.isEmpty() && config.isUltracode());
        if (!"status".equals(rest)) {
            config.setUltracode(turningOn);
            try {
                config.saveLoadedOrGlobal();
            } catch (java.io.IOException error) {
                return new Resolution(Status.INVALID, command,
                        "Ultracode could not be persisted: " + error.getMessage()
                                + "; no durable change was made.", null);
            }
        }
        String requirement = config.supportsUltracode()
                ? " It needs a model that offers " + config.ultracodeCapabilities().requiresEffort()
                        + " effort; otherwise Claude Code starts at the model's highest level."
                : "";
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Ultracode " + (config.isUltracode() ? "ON (requested)" : "OFF")
                        + " — applies to subsequent Claude Code turns; while on it replaces the effort level."
                        + requirement,
                null, ultracodeSnapshot(config));
    }

    /** Structured ultracode payload shared by the /ultracode command and the config snapshot. */
    private static ObjectNode ultracodeSnapshot(ChatConfig config) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "ultracode");
        data.put("ultracode", config != null && config.isUltracode());
        data.put("supported", config != null && config.supportsUltracode());
        data.put("provider", config == null || config.getProvider() == null ? "" : config.getProvider());
        data.put("model", config == null || config.getModel() == null ? "" : config.getModel());
        String notice = config == null ? null : config.ultracodeCapabilities().notice();
        if (notice != null && !notice.isBlank()) {
            data.put("note", notice);
        }
        return data;
    }

    /** Exact roster name for a case-insensitively matching request, or null when absent. */
    private static String canonicalRoleName(RoleManager roleManager, String requested) {
        return roleManager.getAllRoles().stream()
                .map(RoleConfig::getName)
                .filter(name -> name.equalsIgnoreCase(requested))
                .findFirst()
                .orElse(null);
    }

    // ========================================================================
    // Web /reminder, /reminder-global, /loop, /loop-global: the bare form lists
    // current state; list/add/clear/pause/resume/remove delegate to the SAME
    // file-backed managers the interactive CLI uses, so web edits persist for
    // the project/session exactly like typed commands. Loop "run" dispatches
    // into a live chat process by design; over a headless command run there is
    // no process to fire into, so it reports that honestly and changes nothing.
    // ========================================================================

    private static Resolution resolvePersistenceCommand(
            String name, String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory) {
        boolean loop = name.startsWith("loop");
        boolean global = name.endsWith("-global");
        Path workDir = directory == null ? Path.of(".") : directory;
        String rest = stripQuotes(argumentRegion == null ? "" : argumentRegion.strip());
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? null : input.sessionId();

        if (loop) {
            return resolveLoopCommand(global, rest, command, workDir, sessionId);
        }
        ReminderManager.Scope scope = global
                ? ReminderManager.Scope.PROJECT : ReminderManager.Scope.SESSION;
        ReminderManager reminders = new ReminderManager(JsonUtils.standardMapper(),
                global ? null : (sessionId == null ? "unknown-session" : sessionId),
                workDir);
        return resolveReminderCommand(scope, reminders, rest, command);
    }

    private static Resolution resolveReminderCommand(
            ReminderManager.Scope scope, ReminderManager reminders,
            String rest, String command) {
        try {
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("menu", "reminders");
            data.put("scope", scope == ReminderManager.Scope.PROJECT ? "project" : "session");
            ArrayNode entries = data.putArray("reminders");
            for (String text : reminders.list(scope)) {
                entries.addObject().put("text", text);
            }
            String message;
            if (rest.isEmpty() || rest.equalsIgnoreCase("list") || rest.equalsIgnoreCase("status")) {
                message = reminders.handleCommand(scope, rest.isEmpty() ? "list" : rest);
            } else if (rest.equalsIgnoreCase("clear")) {
                int cleared = reminders.clear(scope);
                data.putArray("reminders");
                String label = scope == ReminderManager.Scope.PROJECT ? "project" : "session";
                message = "Cleared " + cleared + " " + label + " reminder"
                        + (cleared == 1 ? "." : "s.");
            } else if (rest.equalsIgnoreCase("interval")) {
                message = reminders.handleCommand(scope, "interval");
            } else if (rest.toLowerCase(Locale.ROOT).startsWith("interval ")) {
                message = reminders.handleCommand(scope, rest);
            } else {
                String lowered = rest.toLowerCase(Locale.ROOT);
                String text = lowered.startsWith("add ")
                        ? rest.substring(4).strip() : rest;
                // "add" with no argument after whitespace stripping is usage, not reminder text.
                if (text.isEmpty() || "add".equalsIgnoreCase(rest)) {
                    return new Resolution(Status.INVALID, command,
                            "Reminder text cannot be blank.", null);
                }
                ReminderManager.AddResult result = reminders.add(scope, text);
                if (!result.added()) {
                    return new Resolution(Status.INVALID, command, result.message(), null);
                }
                entries.addObject().put("text", text);
                message = result.message();
            }
            return new Resolution(Status.INTERACTION_REQUIRED, command, message, null, data);
        } catch (java.io.IOException error) {
            String label = scope == ReminderManager.Scope.PROJECT ? "project" : "session";
            return new Resolution(Status.INVALID, command,
                    "Could not update " + label + " reminders: "
                            + error.getMessage(), null);
        }
    }

    /**
     * Web {@code /policy-enforce[-global]}: items, trigger and auditor persist in the same files
     * the interactive CLI reads. An audit runs inside a live chat process, so {@code run} reports
     * that and changes nothing.
     */
    private static Resolution resolvePolicyEnforceCommand(
            boolean global, String rest, String command, String sessionId, Path directory) {
        String operation = rest.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (operation.equals("run") || operation.equals("now")) {
            return new Resolution(Status.LIVE_SESSION_REQUIRED, command,
                    command + " run audits inside a live chat process; nothing was started.", null);
        }
        PolicyEnforceManager policy = PolicyEnforceManager.builder(JsonUtils.standardMapper(),
                sessionId == null || sessionId.isBlank() ? "unknown-session" : sessionId,
                directory == null ? Path.of(".") : directory).build();
        return new Resolution(Status.COMPLETED, command, policy.handleCommand(global
                ? ReminderManager.Scope.PROJECT : ReminderManager.Scope.SESSION, rest), null);
    }

    private static Resolution resolveLoopCommand(
            boolean global, String rest, String command, Path workDir, String sessionId) {
        // Persistence paths mirror the interactive CLI (ScheduledLoopManager.stateFileFor*):
        // session loops belong to the web session's own conversation, the one it resumes.
        java.nio.file.Path stateFile = global
                ? ScheduledLoopManager.stateFileForProject(workDir)
                : ScheduledLoopManager.stateFileForSession(sessionId == null ? "unknown-session" : sessionId);
        ScheduledLoopManager loops = new ScheduledLoopManager(prompt -> {
            throw new IllegalStateException(
                    "Loop firing requires a live chat process; this manager only persists edits");
        }, stateFile);
        try {
            String operation = rest.isEmpty() ? "list" : rest.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            String argument = rest.contains(" ") ? rest.split("\\s+", 2)[1].strip() : "";
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("menu", "loops");
            data.put("scope", global ? "project" : "session");
            ArrayNode entries = data.putArray("loops");
            String message;
            switch (operation) {
                case "list", "status", "" -> {
                    for (ScheduledLoopManager.ScheduledLoop loop : loops.list()) {
                        entries.add(loopSnapshot(loop));
                    }
                    message = loops.list().isEmpty()
                            ? "No " + (global ? "project-global" : "session") + " scheduled loops."
                            : "Scheduled " + (global ? "project-global" : "session") + " loops: "
                                    + loops.list().size();
                }
                case "add" -> {
                    ScheduledLoopManager.ScheduledLoop loop = null;
                    if (argument.startsWith("cron ")) {
                        String cronAndPrompt = argument.substring(5).strip();
                        int separator = cronAndPrompt.indexOf(" -- ");
                        if (separator >= 0) {
                            loop = loops.create(cronAndPrompt.substring(0, separator).strip(),
                                    cronAndPrompt.substring(separator + 4).strip());
                        }
                    } else {
                        loop = createIntervalLoop(loops, argument);
                    }
                    if (loop == null) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /loop add <5m|2h30m> <prompt> or "
                                        + "/loop add cron <min hour dom mon dow> -- <prompt> "
                                        + "(minimum interval 5s). No loop was created.", null);
                    }
                    entries.add(loopSnapshot(loop));
                    message = "Scheduled " + (global ? "project-global" : "session")
                            + " loop [" + loop.getId() + "] " + loop.getFormattedInterval()
                            + " — " + loop.getPrompt();
                }
                case "clear" -> {
                    int cleared = loops.clear();
                    message = "Cleared " + cleared + " " + (global ? "project-global" : "session")
                            + " scheduled loop" + (cleared == 1 ? "." : "s.");
                }
                case "pause", "resume", "remove", "delete", "stop" -> {
                    if (argument.isBlank()) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /loop " + operation + " <id>", null);
                    }
                    boolean changed = switch (operation) {
                        case "pause" -> loops.pause(argument);
                        case "resume" -> loops.resume(argument);
                        default -> loops.remove(argument);
                    };
                    if (!changed) {
                        return new Resolution(Status.INVALID, command,
                                (global ? "Project-global" : "Session") + " loop not found: "
                                        + argument, null);
                    }
                    for (ScheduledLoopManager.ScheduledLoop loop : loops.list()) {
                        entries.add(loopSnapshot(loop));
                    }
                    message = (global ? "Project-global" : "Session") + " loop "
                            + operation + "d: " + argument;
                }
                case "run", "now" -> {
                    return new Resolution(Status.LIVE_SESSION_REQUIRED, command,
                            "Running a loop now injects its prompt into a live chat process; "
                                    + "web command runs have no live process to fire into. "
                                    + "The loop stays scheduled and fires on its normal cadence "
                                    + "in the interactive CLI.", null);
                }
                default -> {
                    // Claude-style shorthand: /loop 5m prompt
                    ScheduledLoopManager.ScheduledLoop loop = createIntervalLoop(loops, rest);
                    if (loop == null) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /loop [add] <5m|2h30m> <prompt> | list | clear | "
                                        + "pause <id> | resume <id> | remove <id>.", null);
                    }
                    entries.add(loopSnapshot(loop));
                    message = "Scheduled " + (global ? "project-global" : "session")
                            + " loop [" + loop.getId() + "] " + loop.getFormattedInterval()
                            + " — " + loop.getPrompt();
                }
            }
            return new Resolution(Status.INTERACTION_REQUIRED, command, message, null, data);
        } finally {
            loops.shutdown();
        }
    }

    /** Interval shorthand "5m prompt" split; cron add is handled by the caller. */
    private static ScheduledLoopManager.ScheduledLoop createIntervalLoop(
            ScheduledLoopManager loops, String argument) {
        String[] parts = argument.split("\\s+", 2);
        if (parts.length < 2 || parts[1].isBlank()) return null;
        return loops.create(parts[0], parts[1].strip());
    }

    private static ObjectNode loopSnapshot(ScheduledLoopManager.ScheduledLoop loop) {
        ObjectNode node = JsonUtils.standardMapper().createObjectNode();
        node.put("id", loop.getId());
        node.put("schedule", loop.getSchedule());
        node.put("prompt", loop.getPrompt());
        node.put("status", loop.getStatus().name());
        node.put("interval", loop.getFormattedInterval());
        node.put("fireCount", loop.getFireCount());
        return node;
    }

    // ========================================================================
    // Web /loop-bounded: the same session-scoped persisted state the
    // interactive CLI reads (BoundedLoopManager.stateFileForSession), so web
    // edits land in the same bounded loop set a resumed chat loads. "run"
    // needs a live process to fire into and reports that honestly.
    // ========================================================================

    private static Resolution resolveBoundedLoopCommand(String rest, String command, String sessionId) {
        // Session-scoped only, mirroring the CLI's per-conversation manager.
        java.nio.file.Path stateFile = BoundedLoopManager.stateFileForSession(
                sessionId == null || sessionId.isBlank() ? "unknown-session" : sessionId);
        BoundedLoopManager loops = new BoundedLoopManager(prompt -> {
            throw new IllegalStateException(
                    "Bounded loop firing requires a live chat process; "
                            + "this manager only persists edits");
        }, loop -> { }, stateFile);
        try {
            String operation = rest.isEmpty() ? "list"
                    : rest.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
            String argument = rest.contains(" ") ? rest.split("\\s+", 2)[1].strip() : "";
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            data.put("menu", "bounded-loops");
            data.put("scope", "session");
            ArrayNode entries = data.putArray("boundedLoops");
            String message;
            switch (operation) {
                case "list", "status", "" -> {
                    for (BoundedLoopManager.BoundedLoop loop : loops.list()) {
                        entries.add(boundedLoopSnapshot(loop));
                    }
                    message = loops.list().isEmpty()
                            ? "No bounded loops."
                            : "Bounded loops: " + loops.list().size();
                }
                case "add" -> {
                    BoundedLoopManager.BoundedLoop loop = createBoundedLoop(loops, argument);
                    if (loop == null) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /loop-bounded add <5m|2h30m> <10|1h> <prompt> "
                                        + "(bound: a number = fire count, a duration = total "
                                        + "run time; minimum interval 5s). No loop was created.",
                                null);
                    }
                    entries.add(boundedLoopSnapshot(loop));
                    message = "Bounded loop [" + loop.getId() + "] every "
                            + loop.getFormattedInterval() + " "
                            + loop.getFormattedBound() + " — " + loop.getPrompt();
                }
                case "clear" -> {
                    int cleared = loops.clear();
                    message = "Cleared " + cleared + " bounded loop"
                            + (cleared == 1 ? "." : "s.");
                }
                case "pause", "resume", "remove", "delete", "stop" -> {
                    if (argument.isBlank()) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /loop-bounded " + operation + " <id>", null);
                    }
                    boolean changed = switch (operation) {
                        case "pause" -> loops.pause(argument);
                        case "resume" -> loops.resume(argument);
                        default -> loops.remove(argument);
                    };
                    if (!changed) {
                        return new Resolution(Status.INVALID, command,
                                "Bounded loop not found: " + argument, null);
                    }
                    for (BoundedLoopManager.BoundedLoop loop : loops.list()) {
                        entries.add(boundedLoopSnapshot(loop));
                    }
                    message = "Bounded loop " + operation + "d: " + argument;
                }
                case "run", "now" -> {
                    return new Resolution(Status.LIVE_SESSION_REQUIRED, command,
                            "Running a bounded loop now injects its prompt into a live chat "
                                    + "process; web command runs have no live process to fire "
                                    + "into. The loop stays scheduled and fires on its normal "
                                    + "cadence in the interactive CLI.", null);
                }
                default -> {
                    // Shorthand: /loop-bounded 5m 10 prompt
                    BoundedLoopManager.BoundedLoop loop = createBoundedLoop(loops, rest);
                    if (loop == null) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /loop-bounded [add] <5m|2h30m> <10|1h> <prompt> | "
                                        + "list | clear | pause <id> | resume <id> | remove <id>.",
                                null);
                    }
                    entries.add(boundedLoopSnapshot(loop));
                    message = "Bounded loop [" + loop.getId() + "] every "
                            + loop.getFormattedInterval() + " "
                            + loop.getFormattedBound() + " — " + loop.getPrompt();
                }
            }
            return new Resolution(Status.INTERACTION_REQUIRED, command, message, null, data);
        } finally {
            loops.shutdown();
        }
    }

    /** "<interval> <bound> <prompt>" split for add and shorthand paths. */
    private static BoundedLoopManager.BoundedLoop createBoundedLoop(
            BoundedLoopManager loops, String argument) {
        String[] parts = argument.split("\\s+", 3);
        if (parts.length < 3 || parts[2].isBlank()) return null;
        return loops.create(parts[0], parts[1], parts[2].strip());
    }

    private static ObjectNode boundedLoopSnapshot(BoundedLoopManager.BoundedLoop loop) {
        ObjectNode node = JsonUtils.standardMapper().createObjectNode();
        node.put("id", loop.getId());
        node.put("interval", loop.getInterval());
        node.put("prompt", loop.getPrompt());
        node.put("status", loop.getStatus().name());
        node.put("boundType", loop.getBoundType().name());
        if (loop.getBoundType() == BoundedLoopManager.BoundedLoop.BoundType.COUNT) {
            node.put("boundCount", loop.getBoundCount());
        } else {
            node.put("durationMs", loop.getDurationMs());
        }
        node.put("intervalFormatted", loop.getFormattedInterval());
        node.put("bound", loop.getFormattedBound());
        node.put("remaining", loop.getFormattedRemaining());
        node.put("fireCount", loop.getFireCount());
        if (loop.getCompletionReason() != null) {
            node.put("completionReason", loop.getCompletionReason());
        }
        return node;
    }

    // ========================================================================
    // Web /queue family: the MessageQueue is file-backed per session
    // (~/.kompile/queues/queue-<sessionId>.json) and drained by the live CLI
    // process, so web edits land in the same queue the interactive chat
    // consumes. Enqueue/list/remove/edit/move/clear/status are fully supported;
    // /queue-send and /queue-send-all need a live REPL turn loop and report
    // that honestly instead of pretending to dispatch.
    // ========================================================================

    private static Resolution resolveQueueCommand(
            String name, String argumentRegion, String command, WebChatInput input,
            ChatSessionStateStore store, Path directory) {
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? "unknown-session" : input.sessionId();
        String rest = stripQuotes(argumentRegion == null ? "" : argumentRegion.strip());
        // The queue file is keyed by session id only (not working directory),
        // mirroring MessageQueue.getQueueFilePath so the live CLI and web share it.
        MessageQueue queue = new MessageQueue(sessionId);
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "queue");
        data.put("scope", "session");
        data.set("queued", refreshedEntries(queue));
        switch (name) {
                case "queue" -> {
                    if (rest.isEmpty()) {
                        return new Resolution(Status.INTERACTION_REQUIRED, command,
                                queueSummary(queue), null, data);
                    }
                    MessageQueue.QueuedMessage added = queue.enqueue(rest);
                    if (added == null) {
                        return new Resolution(Status.INVALID, command,
                                "That message is already queued; no change was made.", null, data);
                    }
                    data.set("queued", refreshedEntries(queue));
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            "Message queued [" + added.getId() + "]", null, data);
                }
                case "queues" -> {
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            queueSummary(queue), null, data);
                }
                case "queue-status" -> {
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            queueSummary(queue), null, data);
                }
                case "queue-remove" -> {
                    if (rest.isBlank()) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /queue-remove <id>", null, data);
                    }
                    if (!queue.remove(rest)) {
                        return new Resolution(Status.INVALID, command,
                                "Message not found: " + rest, null, data);
                    }
                    data.set("queued", refreshedEntries(queue));
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            "Removed message [" + rest + "]", null, data);
                }
                case "queue-edit" -> {
                    String[] parts = rest.split("\\s+", 2);
                    if (parts.length < 2 || parts[0].isBlank() || parts[1].isBlank()) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /queue-edit <id> <new message>", null, data);
                    }
                    if (!queue.update(parts[0], parts[1].strip())) {
                        return new Resolution(Status.INVALID, command,
                                "Message not found: " + parts[0], null, data);
                    }
                    data.set("queued", refreshedEntries(queue));
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            "Updated message [" + parts[0] + "]", null, data);
                }
                case "queue-move" -> {
                    String[] parts = rest.split("\\s+", 2);
                    if (parts.length < 2) {
                        return new Resolution(Status.INVALID, command,
                                "Usage: /queue-move <id> <position>", null, data);
                    }
                    int position;
                    try {
                        position = Integer.parseInt(parts[1].strip());
                    } catch (NumberFormatException invalid) {
                        return new Resolution(Status.INVALID, command,
                                "Queue position must be a number: " + parts[1], null, data);
                    }
                    if (position < 1 || position > queue.size()) {
                        return new Resolution(Status.INVALID, command,
                                "Queue position must be between 1 and " + queue.size(), null, data);
                    }
                    if (!queue.move(parts[0], position - 1)) {
                        return new Resolution(Status.INVALID, command,
                                "Message not found: " + parts[0], null, data);
                    }
                    data.set("queued", refreshedEntries(queue));
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            "Moved message [" + parts[0] + "] to position " + position,
                            null, data);
                }
                case "queue-clear" -> {
                    int cleared = queue.size();
                    queue.clear();
                    data.set("queued", refreshedEntries(queue));
                    return new Resolution(Status.INTERACTION_REQUIRED, command,
                            "Queue cleared (" + cleared + " message"
                                    + (cleared == 1 ? ")" : "s)") + ".",
                            null, data);
                }
                case "queue-send", "queue-send-all" -> {
                    return new Resolution(Status.LIVE_SESSION_REQUIRED, command,
                            "Sending queued messages injects them into a live chat turn loop; "
                                    + "web command runs have no live process to dispatch into. "
                                    + "The queue is unchanged and will be consumed by the "
                                    + "interactive CLI (or auto-dequeue at the next turn boundary).",
                            null, data);
                }
                default -> {
                    return new Resolution(Status.NOT_YET_SUPPORTED, command,
                            command + " is not supported by web input.", null, data);
                }
            }
    }

    private static ArrayNode refreshedEntries(MessageQueue queue) {
        ArrayNode entries = JsonUtils.standardMapper().createArrayNode();
        for (MessageQueue.QueuedMessage msg : queue.getAll()) {
            entries.add(queueSnapshot(msg));
        }
        return entries;
    }

    private static ObjectNode queueSnapshot(MessageQueue.QueuedMessage msg) {
        ObjectNode node = JsonUtils.standardMapper().createObjectNode();
        node.put("id", msg.getId());
        node.put("content", msg.getContent());
        node.put("status", msg.getStatus().name());
        node.put("createdAt", msg.getCreatedAt().toString());
        return node;
    }

    private static String queueSummary(MessageQueue queue) {
        if (queue.isEmpty()) return "Queue is empty.";
        StringBuilder text = new StringBuilder("Queued messages (")
                .append(queue.size()).append("):");
        java.util.List<MessageQueue.QueuedMessage> messages = queue.getAll();
        for (int i = 0; i < messages.size(); i++) {
            MessageQueue.QueuedMessage msg = messages.get(i);
            String content = msg.getContent();
            String truncated = content.length() > 70
                    ? content.substring(0, 70) + "…" : content;
            text.append("\n  ").append(i + 1).append(". [").append(msg.getId())
                    .append("] ").append(truncated);
        }
        return text.toString();
    }

    // ========================================================================
    // Web /clear: the interactive CLI starts a fresh transcript (the old one
    // stays resumable). Over web input the CLI cannot own the browser view, so
    // the resolution carries a structured instruction and any arguments are
    // rejected: the BROWSER performs the clear (new chat) on receiving it.
    // Durable session-scoped state (model, role, fast mode) intentionally
    // follows the session id; a brand-new browser chat gets a fresh id and
    // therefore starts clean, while /queue and reminders persist by design.
    // ========================================================================

    private static Resolution resolveClearCommand(
            String command, WebChatInput input,
            ChatSessionStateStore store, Path directory) {
        ObjectNode data = JsonUtils.standardMapper().createObjectNode();
        data.put("menu", "clear");
        String sessionId = input.sessionId() == null || input.sessionId().isBlank()
                ? "" : input.sessionId();
        data.put("sessionId", sessionId);
        return new Resolution(Status.INTERACTION_REQUIRED, command,
                "Starting a new conversation. The previous transcript stays resumable; "
                        + "queued messages and reminders are kept.", null, data);
    }
}
