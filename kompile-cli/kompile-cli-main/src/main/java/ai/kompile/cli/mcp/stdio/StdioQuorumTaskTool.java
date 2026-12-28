package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.metrics.ModelUsageScope;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/**
 * Spawns the same prompt to multiple agents in parallel and returns all results.
 * The caller can use the collected responses to form a quorum/consensus.
 */
public class StdioQuorumTaskTool {

    private static final List<String> SUPPORTED_AGENTS = StdioTaskTool.SUPPORTED_AGENTS;

    private final AgentRegistry agentRegistry;
    private final DirectSubagentRunnerStdio subagentRunner;
    private final ObjectMapper objectMapper;
    private final Path workDir;
    private volatile DelegationMemberListener memberListener;

    public StdioQuorumTaskTool(AgentRegistry agentRegistry,
                               DirectSubagentRunnerStdio subagentRunner,
                               ObjectMapper objectMapper,
                               Path workDir) {
        this.agentRegistry = agentRegistry;
        this.subagentRunner = subagentRunner;
        this.objectMapper = objectMapper;
        this.workDir = workDir;
    }

    /** Announce each voter of a backgrounded quorum as it answers; {@code null} disables it. */
    public void setMemberListener(DelegationMemberListener memberListener) {
        this.memberListener = memberListener;
    }

    public String id() { return "quorum_task"; }

    public String description() {
        return "Spawn the same prompt to multiple independent agent instances in parallel and collect all responses. " +
            "Use this for tasks where you want independent opinions " +
            "to compare, vote on, or synthesize into a consensus.\n\n" +
            "Each agent runs independently with the same prompt. Results are returned together " +
            "so you can identify agreement/disagreement across agents.\n\n" +
            "agent=kompile (alias general) runs Kompile's own agent: the model id auto-routes its provider " +
            "(claude-* to anthropic, gpt-* to openai/codex, glm-* to zai); ambiguous multi-host families error " +
            "naming candidates — pass provider= or call resolve_model first. " +
            "Available agents: codex, claude, opencode, gemini, qwen, pi.";
    }

    public String compactHint() {
        return "Same prompt in parallel: agents=[kompile,kompile], provider/model/authentication_method. Anthropic oauth=Claude login; api-key=HTTP API. resolve_model discovers routes. Vendor Agent is separate.";
    }

    public JsonNode parameterSchema() {
        var schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        var props = schema.putObject("properties");

        var desc = props.putObject("description");
        desc.put("type", "string");
        desc.put("description", "A short (3-5 word) description of the task");

        var prompt = props.putObject("prompt");
        prompt.put("type", "string");
        prompt.put("description", "The prompt to send to all agents. Each agent receives this identically.");

        var agents = props.putObject("agents");
        agents.put("type", "array");
        agents.put("description", "List of agents to query. Each receives the same prompt in parallel.");
        var items = agents.putObject("items");
        items.put("type", "string");
        ArrayNode enumValues = items.putArray("enum");
        SUPPORTED_AGENTS.forEach(enumValues::add);
        agents.put("minItems", 2);

        var model = props.putObject("model");
        model.put("type", "string");
        model.put("description", "Optional model override for every instance. When omitted, each agent resolves the selected role, project, user, then provider native default. For agent=kompile the id auto-routes the provider (claude-* to anthropic, ...); ambiguous multi-host families error listing candidates.");

        props.putObject("authentication_method").put("type", "string").put("description",
                "Auth route for Kompile-native instances: " + ChatConfig.ANTHROPIC_AUTH_ROUTES + ".")
                .putArray("enum").add("oauth").add("native").add("api-key");
        props.putObject("credential").put("type", "string").put("description", SubagentRoutes.CREDENTIAL_PARAM);
        var provider = props.putObject("provider");
        provider.put("type", "string");
        provider.put("description", "Optional Kompile chat provider override for instances running on agent=kompile/general (e.g. anthropic, openai, zai). Selects the provider's own auth route. Anthropic defaults to Claude Code login; authentication_method=api-key selects its separate HTTP API. Use resolve_model for exact provider/model/auth arguments.");

        var thinking = props.putObject("thinking");
        thinking.put("type", "string");
        thinking.put("description", "Optional thinking/effort override for every instance. When omitted, role exact-model/default thinking precedes project/user defaults. Maps to each agent's native flag.");

        var role = props.putObject("role");
        role.put("type", "string");
        role.put("description", "Optional role to assign to all agents. When omitted, each agent's persisted role assignment is used. Roles may define per-agent launch defaults.");

        props.putObject("task_type").put("type", "string").put("description",
                "Optional eval category / task type (e.g. coding, reasoning, grounding). When supplied without explicit model+provider (or with model='auto'), PeerTaskScheduler distributes kompile voters across the top-ranked peer+model candidates for that task type.");
        props.putObject("local_only").put("type", "boolean").put("default", false).put("description",
                "When peer-scheduling quorum voters via task_type, restrict candidates to locally hosted models.");

        schema.putArray("required").add("description").add("prompt").add("agents");
        return schema;
    }

    @SuppressWarnings("unchecked")
    public ToolResult execute(Map<String, Object> arguments) {
        String desc = (String) arguments.getOrDefault("description", "");
        String prompt = (String) arguments.getOrDefault("prompt", "");
        Object agentsObj = arguments.get("agents");
        String roleName = (String) arguments.get("role");
        String model = (String) arguments.get("model");
        String thinking = (String) arguments.get("thinking");
        String provider = (String) arguments.get("provider");
        String authenticationMethod = (String) arguments.get("authentication_method");
        String credential = (String) arguments.get("credential");
        String taskType = arguments.get("task_type") instanceof String s ? s.trim() : null;
        boolean localOnly = Boolean.TRUE.equals(arguments.get("local_only"));
        // Pool threads do not inherit the caller's usage scope: bind it so instance tokens attribute here.
        ModelUsageScope.Handle usageScope = ModelUsageScope.current();

        if (prompt == null || prompt.isEmpty()) {
            return ToolResult.error("prompt is required");
        }

        List<String> agentNames;
        if (agentsObj instanceof List) {
            agentNames = (List<String>) agentsObj;
        } else {
            return ToolResult.error("agents must be an array of agent names");
        }

        if (agentNames.size() < 2) {
            return ToolResult.error("At least 2 agents are required for a quorum. Use 'task' for single-agent delegation.");
        }
        for (String agentName : agentNames) {
            if (!StdioTaskTool.isSupportedAgent(agentName)) {
                return ToolResult.error("Agent '" + agentName
                    + "' is not available. Available agents: " + String.join(", ", SUPPORTED_AGENTS) + ".");
            }
        }

        System.err.println("\u001B[32m  ⟳ Quorum task: " + desc + " (" + agentNames.size() + " agents)\u001B[0m");
        System.err.flush();

        // Run all agents in parallel
        ExecutorService executor = Executors.newFixedThreadPool(agentNames.size());
        CompletionService<AgentResult> completions = new ExecutorCompletionService<>(executor);
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        List<AgentFuture> futures = new ArrayList<>();
        Map<String, Integer> totalByAgent = new HashMap<>();
        for (String agentName : agentNames) {
            totalByAgent.merge(agentName, 1, Integer::sum);
        }
        Map<String, Integer> seenByAgent = new HashMap<>();

        // Resolve top-N distinct peer+model candidates when task_type (or model/provider=auto) is set
        List<ai.kompile.cli.main.sync.PeerTaskRouteResolver.ResolvedRoute> scheduledRoutes =
                ai.kompile.cli.main.sync.PeerTaskRouteResolver.resolveTopRoutesForTask(
                        workDir, taskType, model, provider, roleName, desc + " " + prompt, localOnly, agentNames.size());
        int scheduledIdx = 0;

        for (String agentName : agentNames) {
            int instance = seenByAgent.merge(agentName, 1, Integer::sum);
            String label = totalByAgent.get(agentName) > 1 ? agentName + "#" + instance : agentName;
            String voterModel = model;
            String voterProvider = provider;
            if (!scheduledRoutes.isEmpty() && KompileNativeTaskRunner.supports(agentName)) {
                var route = scheduledRoutes.get(scheduledIdx % scheduledRoutes.size());
                scheduledIdx++;
                voterProvider = route.provider();
                voterModel = route.model();
                label = label + "[" + route.peer() + "/" + route.candidate().model() + "]";
            }
            final String fModel = voterModel;
            final String fProvider = voterProvider;
            futures.add(new AgentFuture(label,
                completions.submit(ModelUsageScope.bind(usageScope, TaskLineage.wrapNamed("quorum:" + label,
                        () -> runAgent(agentName, prompt, roleName, fModel, thinking, fProvider, authenticationMethod, credential, desc, stop))))));
        }

        // A backgrounded quorum announces each voter as it answers, in completion order; the
        // quorum result below still reads every voter in input order once all have answered.
        DelegationMemberListener listener = memberListener;
        String batchId = listener == null ? null : DelegationMemberListener.backgroundBatchId();
        if (batchId != null) {
            for (AgentFuture entry : futures) {
                StdioMultiTaskTool.notifyMember(() -> listener.memberStarted(batchId, id(), entry.label));
            }
            Map<Future<AgentResult>, AgentFuture> pending = new IdentityHashMap<>();
            for (AgentFuture entry : futures) pending.put(entry.future, entry);
            try {
                while (!pending.isEmpty()) {
                    Future<AgentResult> done = completions.take();
                    AgentFuture entry = pending.remove(done);
                    if (entry == null) continue;
                    AgentResult result = voterResult(done);
                    StdioMultiTaskTool.notifyMember(() -> listener.memberFinished(batchId, id(), entry.label,
                            result.success, result.output));
                }
            } catch (InterruptedException e) {
                stop.set(true);
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                for (AgentFuture entry : pending.values()) {
                    StdioMultiTaskTool.notifyMember(() -> listener.memberCancelled(batchId, id(), entry.label));
                }
                return ToolResult.error("Quorum task cancelled; active agent cancellation requested");
            }
        }

        // Collect results — full output goes to file, summary to tool result
        StringBuilder fullOutput = new StringBuilder();
        fullOutput.append("# Quorum Results: ").append(desc).append("\n\n");
        fullOutput.append("**Agents queried:** ").append(String.join(", ", agentNames)).append("\n\n");

        int succeeded = 0;
        int failed = 0;
        List<String> successfulAgents = new ArrayList<>();
        // Per-agent summaries for the inline result
        StringBuilder summaryOutput = new StringBuilder();

        for (AgentFuture entry : futures) {
            String agentName = entry.label;
            fullOutput.append("---\n\n");
            fullOutput.append("## Agent: ").append(agentName).append("\n\n");

            try {
                // Like task, there is no wall-clock limit: wait until the agent finishes.
                AgentResult result = entry.future.get();
                if (result.success) {
                    succeeded++;
                    successfulAgents.add(agentName);
                    fullOutput.append(result.output).append("\n\n");
                    // Build a brief per-agent summary
                    summaryOutput.append("- **").append(agentName).append("**: ")
                        .append(truncateForSummary(result.output, 200)).append("\n");
                } else {
                    failed++;
                    fullOutput.append("**Failed:** ").append(result.output).append("\n\n");
                    summaryOutput.append("- **").append(agentName).append("**: FAILED — ")
                        .append(truncateForSummary(result.output, 100)).append("\n");
                }
            } catch (InterruptedException e) {
                stop.set(true);
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                return ToolResult.error("Quorum task cancelled; active agent cancellation requested");
            } catch (Exception e) {
                failed++;
                fullOutput.append("**Error:** ").append(e.getMessage()).append("\n\n");
                summaryOutput.append("- **").append(agentName).append("**: ERROR — ").append(e.getMessage()).append("\n");
            }
        }

        executor.shutdownNow();

        fullOutput.append("---\n\n");
        fullOutput.append("**Summary:** ").append(succeeded).append("/").append(agentNames.size())
              .append(" agents responded successfully.");

        System.err.println("\u001B[32m  ✓ Quorum complete: " + succeeded + "/" + agentNames.size() + " succeeded\u001B[0m");
        System.err.flush();

        // Write full output to file
        Path resultFile = writeQuorumResultToFile(desc, fullOutput.toString());

        // Build concise tool result
        StringBuilder toolResult = new StringBuilder();
        toolResult.append("## Quorum Results: ").append(desc).append("\n\n");
        toolResult.append(succeeded).append("/").append(agentNames.size()).append(" agents responded successfully.\n\n");
        toolResult.append(summaryOutput).append("\n");
        toolResult.append("**Full output written to:** `").append(resultFile.toAbsolutePath()).append("`\n");
        toolResult.append("Use the `read` tool to access the full results if needed.");

        return ToolResult.success("quorum_task", toolResult.toString(),
            Map.of("description", desc,
                   "agentsQueried", String.join(",", agentNames),
                   "agentsSucceeded", String.join(",", successfulAgents),
                   "succeeded", succeeded,
                   "failed", failed,
                   "resultFile", resultFile.toAbsolutePath().toString()));
    }

    /** The answer of a voter that has already ended. */
    private static AgentResult voterResult(Future<AgentResult> done) throws InterruptedException {
        try {
            return done.get();
        } catch (CancellationException cancelled) {
            return new AgentResult(false, "Cancelled.");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause() == null ? failed : failed.getCause();
            return new AgentResult(false, cause.getMessage());
        }
    }

    private AgentResult runAgent(String agentName, String prompt, String roleName,
                                 String model, String thinking, String provider, String authenticationMethod,
                                 String credential, String desc,
                                 java.util.concurrent.atomic.AtomicBoolean stop) {
        try {
            AgentConfig agentConfig = AgentConfig.builder(agentName)
                .displayName(agentName.substring(0, 1).toUpperCase() + agentName.substring(1))
                .description("External " + agentName + " agent")
                .systemPrompt(prompt).isSubagent(true).canSpawnSubagents(false)
                .roleName(roleName)
                .modelOverride(model)
                .thinkingOverride(thinking)
                .providerOverride(provider)
                .authenticationMethodOverride(authenticationMethod)
                .credentialOverride(credential)
                .build();

            String result = StdioTaskTool.runWithCancellation(subagentRunner.forkForSubagent(), agentConfig, prompt, null, stop::get);
            if (StdioTaskTool.isAgentMissing(result)) {
                return new AgentResult(false, agentName + " is not installed.");
            }
            return new AgentResult(true, result);
        } catch (RateLimitException e) {
            return new AgentResult(false, "Rate limited.");
        } catch (Exception e) {
            return new AgentResult(false, e.getMessage());
        }
    }

    private Path writeQuorumResultToFile(String desc, String fullOutput) {
        try {
            Path resultsDir = workDir.resolve(".kompile").resolve("task-results");
            Files.createDirectories(resultsDir);

            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            String sanitizedDesc = desc.replaceAll("[^a-zA-Z0-9_-]", "_");
            if (sanitizedDesc.length() > 40) sanitizedDesc = sanitizedDesc.substring(0, 40);
            Path resultFile = resultsDir.resolve("quorum-" + sanitizedDesc + "-" + timestamp + ".md");

            Files.writeString(resultFile, fullOutput, StandardCharsets.UTF_8);
            System.err.println("\033[2m  Full quorum output written to: " + resultFile + "\033[0m");
            System.err.flush();
            return resultFile;
        } catch (IOException e) {
            System.err.println("\033[31m  Warning: Could not write quorum result file: " + e.getMessage() + "\033[0m");
            try {
                Path tempFile = SessionTmpPaths.createTempFile("kompile-quorum-", ".md");
                Files.writeString(tempFile, fullOutput, StandardCharsets.UTF_8);
                return tempFile;
            } catch (IOException e2) {
                return workDir.resolve(".kompile-quorum-result-unavailable.md");
            }
        }
    }

    private static String truncateForSummary(String text, int maxChars) {
        if (text == null || text.isEmpty()) return "(empty)";
        // Take first line or first maxChars, whichever is shorter
        String firstLine = text.split("\n", 2)[0].trim();
        if (firstLine.length() <= maxChars) return firstLine;
        return firstLine.substring(0, maxChars) + "...";
    }

    private static class AgentResult {
        final boolean success;
        final String output;

        AgentResult(boolean success, String output) {
            this.success = success;
            this.output = output;
        }
    }

    private static class AgentFuture {
        final String label;
        final Future<AgentResult> future;

        AgentFuture(String label, Future<AgentResult> future) {
            this.label = label;
            this.future = future;
        }
    }
}
