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
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelContextResolver;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.roles.RoleConfig;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.usage.UsageRegressionCache;
import ai.kompile.cli.main.usage.UsageRegressionDetector;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Alarm;
import ai.kompile.cli.main.usage.UsageRegressionDetector.Snapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Machine-readable description of the configured {@code kompile-cli-main} chat harness.
 *
 * <p>The browser and other thin clients use this contract instead of duplicating the
 * harness persona/role roster or provider context limits. The report deliberately contains
 * no credentials, environment values, system prompts, or tool policies.</p>
 */
public final class ChatHarnessCapabilities {

    private static final int MIN_INPUT_BUDGET = 512;
    private static final int MAX_SYSTEM_OVERHEAD = 1_024;

    private ChatHarnessCapabilities() {
    }

    public record Persona(
            String name,
            String displayName,
            String description,
            String selectorType,
            String selectorValue,
            boolean defaultPersona,
            boolean custom,
            boolean available) {
    }

    public record Report(
            String engine,
            boolean available,
            String status,
            String provider,
            String model,
            String chatMode,
            int contextWindow,
            int maxOutputTokens,
            int inputBudgetTokens,
            double compactTriggerRatio,
            boolean memoryEnabled,
            boolean ragEnabled,
            boolean workflowEnabled,
            boolean attachmentsSupported,
            List<Persona> personas,
            List<Alarm> usageAlarms,
            boolean autoCompactEnabled,
            int contextWindowOverride,
            int maxOutputTokensOverride,
            String localCompactionMode,
            int modelMaxContextWindow) {
        public Report {
            personas = personas == null ? List.of() : List.copyOf(personas);
            usageAlarms = usageAlarms == null ? List.of() : List.copyOf(usageAlarms);
            localCompactionMode = (localCompactionMode == null || localCompactionMode.isBlank())
                    ? ChatConfig.LOCAL_COMPACTION_MODE_TIERED : localCompactionMode;
        }

        public Report(
                String engine, boolean available, String status, String provider, String model,
                String chatMode, int contextWindow, int maxOutputTokens, int inputBudgetTokens,
                double compactTriggerRatio, boolean memoryEnabled, boolean ragEnabled,
                boolean workflowEnabled, boolean attachmentsSupported, List<Persona> personas,
                List<Alarm> usageAlarms, boolean autoCompactEnabled, int contextWindowOverride,
                int maxOutputTokensOverride, String localCompactionMode) {
            this(engine, available, status, provider, model, chatMode, contextWindow, maxOutputTokens,
                    inputBudgetTokens, compactTriggerRatio, memoryEnabled, ragEnabled, workflowEnabled,
                    attachmentsSupported, personas, usageAlarms, autoCompactEnabled, contextWindowOverride,
                    maxOutputTokensOverride, localCompactionMode, contextWindow);
        }

        public Report(
                String engine, boolean available, String status, String provider, String model,
                String chatMode, int contextWindow, int maxOutputTokens, int inputBudgetTokens,
                double compactTriggerRatio, boolean memoryEnabled, boolean ragEnabled,
                boolean workflowEnabled, boolean attachmentsSupported, List<Persona> personas,
                List<Alarm> usageAlarms) {
            this(engine, available, status, provider, model, chatMode, contextWindow, maxOutputTokens,
                    inputBudgetTokens, compactTriggerRatio, memoryEnabled, ragEnabled, workflowEnabled,
                    attachmentsSupported, personas, usageAlarms, true, 0, 0, ChatConfig.LOCAL_COMPACTION_MODE_TIERED,
                    contextWindow);
        }

        public Report(
                String engine, boolean available, String status, String provider, String model,
                String chatMode, int contextWindow, int maxOutputTokens, int inputBudgetTokens,
                double compactTriggerRatio, boolean memoryEnabled, boolean ragEnabled,
                boolean workflowEnabled, boolean attachmentsSupported, List<Persona> personas) {
            this(engine, available, status, provider, model, chatMode, contextWindow, maxOutputTokens,
                    inputBudgetTokens, compactTriggerRatio, memoryEnabled, ragEnabled, workflowEnabled,
                    attachmentsSupported, personas, List.of(), true, 0, 0, ChatConfig.LOCAL_COMPACTION_MODE_TIERED,
                    contextWindow);
        }
    }

    public static Report inspect(Path workingDirectory) {
        return inspect(workingDirectory, false);
    }

    public static Report inspect(Path workingDirectory, boolean globalConfig) {
        Path workDir = workingDirectory == null
                ? Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize()
                : workingDirectory.toAbsolutePath().normalize();
        ChatConfig config = globalConfig ? ChatConfig.loadGlobalOrFromEnv() : ChatConfig.loadOrFromEnv(workDir);
        return inspect(workDir, config);
    }

    public static Report inspect(Path workingDirectory, ChatConfig config) {
        AgentRegistry registry = new AgentRegistry();
        for (AgentConfig custom : new CustomAgentLoader(workingDirectory).loadAll().values()) {
            registry.register(custom);
        }
        RoleManager roles = new RoleManager(workingDirectory);

        String defaultAgent = config != null && config.getDefaultAgent() != null
                && !config.getDefaultAgent().isBlank()
                ? config.getDefaultAgent() : "coder";
        boolean ready = isRunnable(config);
        List<Persona> personas = new ArrayList<>();
        for (AgentConfig agent : registry.getPrimaryAgents()) {
            personas.add(new Persona(
                    agent.getName(), agent.getDisplayName(), agent.getDescription(),
                    "agent", agent.getName(), agent.getName().equals(defaultAgent),
                    agent.isCustom(), ready));
        }
        for (RoleConfig role : roles.getAllRoles()) {
            personas.add(new Persona(
                    "role:" + role.getName(), role.getDisplayName(), role.getDescription(),
                    "role", role.getName(), false, role.isCustom(), ready));
        }

        if (config != null && "passthrough".equalsIgnoreCase(config.getChatMode())) {
            personas.clear();
            personas.add(new Persona(config.getPassthroughAgent(), config.getPassthroughAgent(),
                    "Managed native framework (its own vendor login and model)", "agent",
                    config.getPassthroughAgent(), true, false, ready));
        }
        int contextWindow = 0;
        int modelMaxContextWindow = 0;
        int maxOutputTokens = 0;
        int inputBudgetTokens = 0;
        boolean passthrough = config != null && "passthrough".equalsIgnoreCase(config.getChatMode());
        if (!passthrough && config != null && config.getModel() != null && !config.getModel().isBlank()) {
            ModelContextResolver resolver = new ModelContextResolver();
            ModelContextResolver.ModelLimits limits = resolver.resolveLimits(config, null);
            modelMaxContextWindow = resolver.resolveNativeMaxContextWindow(config, null);
            contextWindow = limits.contextWindow();
            if (modelMaxContextWindow > 0 && contextWindow > modelMaxContextWindow) {
                contextWindow = modelMaxContextWindow;
            }
            if (modelMaxContextWindow <= 0) {
                modelMaxContextWindow = contextWindow;
            }
            maxOutputTokens = Math.max(0, Math.min(
                    limits.maxOutputTokens(), Math.max(0, contextWindow / 2)));
            int systemOverhead = Math.min(
                    MAX_SYSTEM_OVERHEAD, Math.max(64, contextWindow / 8));
            inputBudgetTokens = Math.max(
                    MIN_INPUT_BUDGET, contextWindow - maxOutputTokens - systemOverhead);
        }

        String status = status(config);
        ObjectMapper mapper = JsonUtils.standardMapper();
        boolean workflowEnabled = HarnessConfig.load(mapper).isJudgeGlobalEnabled();
        boolean attachmentsSupported = false;
        if (ready && !passthrough) {
            try (DirectLlmClient client = new DirectLlmClient(
                    config, mapper, workingDirectory)) {
                attachmentsSupported = client.supportsAttachments(null);
            }
        }
        List<Alarm> usageAlarms = UsageRegressionCache.readCached()
                .map(Snapshot::alarms)
                .orElse(List.of());
        UsageRegressionCache.refreshAsyncIfStale(null);
        return new Report(
                "kompile-cli-main",
                ready,
                status,
                config == null ? "" : empty(passthrough ? config.getPassthroughAgent() : config.getProvider()),
                config == null ? "" : empty(config.getModel()),
                config == null ? "" : empty(config.getChatMode()),
                contextWindow,
                maxOutputTokens,
                inputBudgetTokens,
                config == null ? 0.85d : config.getAutoCompactThreshold(),
                !passthrough && (config == null || config.isDefaultMemory()),
                !passthrough && config != null && config.isDefaultRag(),
                !passthrough && workflowEnabled,
                attachmentsSupported,
                List.copyOf(personas),
                usageAlarms,
                config == null || config.isAutoCompactEnabled(),
                config == null ? 0 : config.getContextWindowTokens(),
                config == null ? 0 : config.getMaxOutputTokens(),
                config == null ? ChatConfig.LOCAL_COMPACTION_MODE_TIERED : config.getLocalCompactionMode(),
                modelMaxContextWindow);
    }

    public static String toJson(Report report) {
        if (report == null) {
            return "{\"engine\":\"kompile-cli-main\",\"available\":false,"
                    + "\"status\":\"capability serialization failed\",\"personas\":[]}";
        }
        ObjectNode root = JsonUtils.standardMapper().createObjectNode();
        root.put("engine", report.engine());
        root.put("available", report.available());
        root.put("status", report.status());
        root.put("provider", report.provider());
        root.put("model", report.model());
        root.put("chatMode", report.chatMode());
        root.put("contextWindow", report.contextWindow());
        root.put("modelMaxContextWindow", report.modelMaxContextWindow());
        root.put("maxOutputTokens", report.maxOutputTokens());
        root.put("inputBudgetTokens", report.inputBudgetTokens());
        root.put("compactTriggerRatio", report.compactTriggerRatio());
        root.put("autoCompactEnabled", report.autoCompactEnabled());
        root.put("contextWindowOverride", report.contextWindowOverride());
        root.put("maxOutputTokensOverride", report.maxOutputTokensOverride());
        root.put("localCompactionMode", report.localCompactionMode());
        root.put("memoryEnabled", report.memoryEnabled());
        root.put("ragEnabled", report.ragEnabled());
        root.put("workflowEnabled", report.workflowEnabled());
        root.put("attachmentsSupported", report.attachmentsSupported());
        boolean passthrough = "passthrough".equalsIgnoreCase(report.chatMode());
        ArrayNode frameworks = root.putArray("frameworks");
        ChatConfig.getPassthroughAgents().forEach((id, label) -> {
            ObjectNode nativeFramework = frameworks.addObject();
            nativeFramework.put("id", id);
            nativeFramework.put("name", label);
            nativeFramework.put("displayName", label);
            nativeFramework.put("mode", "passthrough");
            nativeFramework.put("managed", true);
            nativeFramework.put("supported", ai.kompile.cli.main.chat.agent.SubprocessAgentRunner.supportsHeadless(id));
            nativeFramework.put("available", ai.kompile.cli.main.chat.agent.SubprocessAgentRunner.supportsHeadless(id)
                    && ai.kompile.cli.main.chat.agent.SubprocessAgentRunner.resolveAgentBinary(id) != null);
        });
        ObjectNode controls = root.putObject("webControls");
        controls.put("supported", !passthrough);
        if (passthrough) controls.put("limitation", "One-turn native run; process-tree cancellation only. No background, live input, subagent or native interactive approval controls.");
        controls.put("optIn", true);
        controls.put("option", "--web-controls");
        controls.put("version", 1);
        controls.put("inputFormat", "web-json");
        controls.put("outputFormat", "stream-json");
        controls.put("framing", "initial web-json line followed by control JSONL");
        controls.put("maxFrameBytes", WebHarnessControls.MAX_FRAME_BYTES);
        controls.put("maxInitialBytes", WebHarnessControls.MAX_INITIAL_BYTES);
        controls.put("maxQueuedInputs", 64);
        controls.put("maxRequests", 4096);
        controls.put("eofBehavior", "drain accepted input and background completions, then result");
        controls.putArray("actions").add("background").add("process_list").add("process_output")
                .add("process_kill").add("process_unmonitor").add("input").add("command").add("subagent_input").add("subagent_cancel")
                .add("workflow_approve");
        if (passthrough) {
            controls.putArray("actions");
            controls.put("eofBehavior", "one turn; stdin is not a native interaction channel");
        }
        // Slash commands the running harness answers itself; other builtins wait for the run to end.
        ArrayNode liveCommands = controls.putArray("liveCommands");
        ChatCommandCatalog.liveRunCommands().stream().sorted().forEach(liveCommands::add);
        controls.putArray("events").add("control").add("activity").add("turn_started").add("turn_complete");
        if (passthrough) { controls.putArray("liveCommands"); controls.putArray("events"); }
        controls.put("backgroundEligibility", "blocking subagent invocation only; acknowledged after detach");
        ObjectNode webInput = root.putObject("webInput");
        webInput.put("format", WebChatInput.FORMAT);
        webInput.put("version", WebChatInput.VERSION);
        webInput.put("option", "--input-format");
        webInput.putArray("requiredFields").add("version").add("rawInput");
        webInput.putArray("optionalFields").add("supplementalContext").add("sessionId").add("configQuery")
                .add("modelVendor").add("workflowApprove").add("insightsQuery").add("insightsTopic")
                .add("insightsQuestion").add("timelineFollow");
        // timelineFollow streams NDJSON lines ({"type":"timeline"|"timeline_end"}) until the process ends.
        webInput.put("timelineFollow", "ndjson");
        webInput.put("commandEvent", "command");
        webInput.putArray("commandLifecycle").add("session").add("command").add("result");
        webInput.putArray("commandStatuses").add("COMPLETED").add("UNKNOWN_COMMAND")
                .add("TERMINAL_REQUIRED").add("LIVE_SESSION_REQUIRED").add("NOT_YET_SUPPORTED")
                .add("INTERACTION_REQUIRED").add("INVALID");
        webInput.put("skillDiscovery", "/skills");
        webInput.put("durableSessionCommands", true);
        webInput.putArray("durableSessionCommandNames").add("model").add("role").add("fast")
                .add("ultracode");
        webInput.put("durableSessionCommandsNote",
                "/model, /role, /fast, and /ultracode persist their selections per session id + working "
                        + "directory; a stored model or role applies to later MODEL_INPUT turns "
                        + "and /fast and /ultracode write the chat configuration toggle.");
        if (passthrough) {
            webInput.putArray("durableSessionCommandNames").add("model").add("thinking");
            webInput.put("durableSessionCommandsNote", "Native /model accepts the framework's own model ID, or <framework>:<model> "
                    + "to switch this chat to another native framework; /thinking takes the model's own effort levels. "
                    + "Both persist for this chat only.");
        }
        // Also the browser's slash menu: description is the terminal menu's; live = answered mid-run.
        ArrayNode commands = root.putArray("commands");
        for (var entry : ChatCommandCatalog.entries()) {
            ObjectNode command = commands.addObject();
            command.put("name", entry.name());
            command.put("kind", "builtin");
            command.put("webSupport", entry.webSupport().name());
            command.put("description", ChatCompleter.description(entry.name()));
            command.put("live", ChatCommandCatalog.isLiveRunCommand(entry.name().substring(1)));
            List<String[]> subArgs = ChatCompleter.subArguments(entry.name());
            if (!subArgs.isEmpty()) {
                ArrayNode subcommands = command.putArray("subcommands");
                for (String[] sub : subArgs) {
                    if (sub == null || sub.length == 0 || sub[0] == null || sub[0].isBlank()) continue;
                    ObjectNode subNode = subcommands.addObject();
                    subNode.put("name", sub[0]);
                    subNode.put("description", sub.length > 1 && sub[1] != null ? sub[1] : "");
                }
            }
        }
        ArrayNode personas = root.putArray("personas");
        for (Persona persona : report.personas()) {
            ObjectNode node = personas.addObject();
            node.put("name", persona.name());
            node.put("displayName", persona.displayName());
            node.put("description", persona.description());
            node.put("selectorType", persona.selectorType());
            node.put("selectorValue", persona.selectorValue());
            node.put("defaultPersona", persona.defaultPersona());
            node.put("custom", persona.custom());
            node.put("available", persona.available());
        }
        ArrayNode alarms = root.putArray("usageAlarms");
        for (Alarm alarm : report.usageAlarms()) {
            alarms.add(UsageRegressionDetector.alarmToJson(alarm));
        }
        return root.toString();
    }

    private static boolean isRunnable(ChatConfig config) {
        if (config != null && "passthrough".equalsIgnoreCase(config.getChatMode()))
            return config.isPassthroughManaged()
                    && ai.kompile.cli.main.chat.agent.SubprocessAgentRunner.supportsHeadless(config.getPassthroughAgent())
                    && ai.kompile.cli.main.chat.agent.SubprocessAgentRunner.resolveAgentBinary(config.getPassthroughAgent()) != null;
        return config != null && config.isValid() && !config.isKompileServer();
    }

    private static String status(ChatConfig config) {
        if (config == null) {
            return "No chat provider configured yet. Open Accounts & Sign-In in the web UI (or run `kompile chat --setup`).";
        }
        if ("passthrough".equalsIgnoreCase(config.getChatMode())) {
            return isRunnable(config) ? "ready (bounded native passthrough; no live controls)"
                    : "Native web passthrough requires an installed managed framework with a verified structured/exact-resume contract.";
        }
        if (config.isKompileServer()) {
            return "Web harness chat cannot target the same Kompile chat server recursively; configure a direct or kompile-local provider.";
        }
        if (!config.isValid()) {
            return "The configured provider/model is incomplete. Open Accounts & Sign-In in the web UI (or run `kompile chat --setup`).";
        }
        return "ready";
    }

    private static String empty(String value) {
        return value == null ? "" : value;
    }
}
