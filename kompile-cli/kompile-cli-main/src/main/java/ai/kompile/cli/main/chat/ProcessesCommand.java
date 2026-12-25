/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.CustomAgentLoader;
import ai.kompile.cli.main.chat.agent.SubagentBreakdown;
import ai.kompile.cli.main.chat.agent.SubagentResumeService;
import ai.kompile.cli.main.chat.exec.WebCommandResolver;
import ai.kompile.cli.main.chat.exec.WebHarnessSettings;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ProcessLimitsConfig;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import ai.kompile.cli.main.sync.PeerLogClient;
import ai.kompile.cli.main.coordination.AgentEntry;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

/**
 * Unified process, active agent session, and subagent manager CLI command.
 * Serves both terminal operators and the web chat harness REST API as a single
 * authoritative backend with zero duplicated store or policy logic.
 */
@CommandLine.Command(
        name = "processes",
        aliases = {"procs"},
        description = "Inspect and manage background processes, active agents, subagents, and limits",
        mixinStandardHelpOptions = true,
        subcommands = {
                ProcessesCommand.ListCmd.class,
                ProcessesCommand.LogsCmd.class,
                ProcessesCommand.LogCmd.class,
                ProcessesCommand.OutputCmd.class,
                ProcessesCommand.KillCmd.class,
                ProcessesCommand.CleanupCmd.class,
                ProcessesCommand.ConfigCmd.class,
                ProcessesCommand.ConfigSetCmd.class,
                ProcessesCommand.SubagentsCmd.class,
                ProcessesCommand.SubagentShowCmd.class,
                ProcessesCommand.SubagentBreakdownCmd.class,
                ProcessesCommand.SubagentConfigSaveCmd.class,
                ProcessesCommand.EnforcersCmd.class,
                ProcessesCommand.EnforcerSaveCmd.class
        }
)
public class ProcessesCommand implements Callable<Integer> {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern DURABLE_CHILD_ID = Pattern.compile("^subagent-[A-Za-z0-9_-]+$");
    private static final int MAX_HISTORY_TURNS = 30;
    private static final int MAX_HISTORY_CHARS = 65_536;

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return 0;
    }

    static Path resolveWorkDir(String workingDir) {
        if (workingDir == null || workingDir.isBlank()) {
            return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        }
        return Path.of(workingDir.trim()).toAbsolutePath().normalize();
    }

    static Path resolveKompileHome(String homeOverride) {
        if (homeOverride != null && !homeOverride.isBlank()) {
            return Path.of(homeOverride.trim()).toAbsolutePath().normalize();
        }
        return KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
    }

    static boolean isPidAlive(long pid) {
        if (pid <= 1) return false;
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    static String effectiveKind(ProcessCoordEntry entry) {
        if (entry == null) return "command";
        Map<String, String> meta = entry.getMetadata();
        if (meta != null) {
            String metaKind = meta.get("kind");
            if ("subagent".equalsIgnoreCase(metaKind)) return "subagent";
            String taskType = meta.get("task_type");
            if ("claude-code".equalsIgnoreCase(meta.get("source"))
                    && taskType != null
                    && ("agent".equals(taskType) || taskType.endsWith("_agent"))) {
                return "subagent";
            }
        }
        String raw = entry.getKind();
        if (raw == null || raw.isBlank()) return "command";
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    static boolean isSubagentProcess(ProcessCoordEntry entry) {
        return "subagent".equals(effectiveKind(entry));
    }

    static ObjectNode processToJson(ProcessCoordEntry entry) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", safe(entry.getProcessId()));
        node.put("sessionId", safe(entry.getSessionId()));
        node.put("parentSessionId", safe(entry.getParentSessionId()));
        node.put("agentName", safe(entry.getAgentName()));
        node.put("roleName", safe(entry.getRoleName()));
        node.put("kind", effectiveKind(entry));
        node.put("resourceClass", safe(entry.getResourceClass()));
        ArrayNode lanes = node.putArray("lanes");
        for (String lane : entry.getLanes()) {
            lanes.add(lane);
        }
        node.put("command", safe(entry.getCommand()));
        node.put("description", safe(entry.getDescription()));
        node.put("pid", entry.getPid());
        boolean alive = isPidAlive(entry.getPid());
        node.put("alive", alive);
        String state = entry.getState() == null || entry.getState().isBlank() ? "UNKNOWN" : entry.getState();
        node.put("state", state);
        if (entry.getStartedAt() != null) {
            node.put("startedAt", entry.getStartedAt().toString());
        } else {
            node.putNull("startedAt");
        }
        if (entry.getEndedAt() != null) {
            node.put("endedAt", entry.getEndedAt().toString());
        } else {
            node.putNull("endedAt");
        }
        if (entry.getStartedAt() != null) {
            Instant end = entry.getEndedAt() != null ? entry.getEndedAt() : Instant.now();
            long durationMs = Math.max(0L, Duration.between(entry.getStartedAt(), end).toMillis());
            node.put("durationMs", durationMs);
        } else {
            node.putNull("durationMs");
        }
        if (entry.getExitCode() != null) {
            node.put("exitCode", entry.getExitCode());
        } else {
            node.putNull("exitCode");
        }
        if (entry.getLastHeartbeat() != null) {
            node.put("lastHeartbeat", entry.getLastHeartbeat().toString());
        } else {
            node.putNull("lastHeartbeat");
        }
        node.put("outputFile", safe(entry.getOutputFile()));
        node.put("monitored", entry.isMonitored());
        node.put("monitorMessage", safe(entry.getMonitorMessage()));
        ObjectNode details = node.putObject("details");
        if (entry.getMetadata() != null) {
            for (Map.Entry<String, String> kv : entry.getMetadata().entrySet()) {
                if (kv.getKey() != null && kv.getValue() != null) {
                    details.put(kv.getKey(), kv.getValue());
                }
            }
        }
        return node;
    }

    static ObjectNode agentToJson(AgentEntry entry) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("sessionId", safe(entry.getSessionId()));
        node.put("agentName", safe(entry.getAgentName()));
        node.put("roleName", safe(entry.getRoleName()));
        node.put("agentType", safe(entry.getAgentType()));
        node.put("parentSessionId", safe(entry.getParentSessionId()));
        node.put("depth", entry.getDepth());
        node.put("task", safe(entry.getTask()));
        node.put("workDir", safe(entry.getWorkDir()));
        node.put("pid", entry.getPid());
        node.put("alive", isPidAlive(entry.getPid()));
        node.put("wakeBridge", entry.isWakeBridge());
        if (entry.getStartedAt() != null) {
            node.put("startedAt", entry.getStartedAt().toString());
        } else {
            node.putNull("startedAt");
        }
        if (entry.getLastHeartbeat() != null) {
            node.put("lastHeartbeat", entry.getLastHeartbeat().toString());
        } else {
            node.putNull("lastHeartbeat");
        }
        return node;
    }

    static ObjectNode instanceToJson(InstanceInfo info) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("name", safe(info.getName()));
        node.put("type", safe(info.getType()));
        node.put("port", info.getPort());
        node.put("pid", info.getPid());
        node.put("alive", isPidAlive(info.getPid()));
        node.put("projectDir", safe(info.getProjectDir()));
        node.put("url", safe(info.getUrl()));
        if (info.getStartedAt() != null) {
            node.put("startedAt", info.getStartedAt().toString());
        } else {
            node.putNull("startedAt");
        }
        return node;
    }

    static ProcessCoordEntry findProcess(List<ProcessCoordEntry> entries, String processId, String sessionId) {
        if (entries == null || processId == null || processId.isBlank()) return null;
        String targetProc = processId.trim();
        String targetSession = sessionId == null ? "" : sessionId.trim();
        // Support composite "sessionId/processId" identifiers too.
        int slash = targetProc.indexOf('/');
        if (slash > 0 && targetSession.isEmpty()) {
            targetSession = targetProc.substring(0, slash);
            targetProc = targetProc.substring(slash + 1);
        }
        ProcessCoordEntry best = null;
        for (ProcessCoordEntry entry : entries) {
            if (!targetProc.equals(entry.getProcessId())) continue;
            if (!targetSession.isEmpty() && !targetSession.equals(entry.getSessionId())) continue;
            if (best == null) {
                best = entry;
            } else {
                // Prefer RUNNING, then newest startedAt.
                boolean entryRunning = "RUNNING".equalsIgnoreCase(entry.getState());
                boolean bestRunning = "RUNNING".equalsIgnoreCase(best.getState());
                if (entryRunning && !bestRunning) {
                    best = entry;
                } else if (entryRunning == bestRunning) {
                    Instant eStart = entry.getStartedAt() != null ? entry.getStartedAt() : Instant.EPOCH;
                    Instant bStart = best.getStartedAt() != null ? best.getStartedAt() : Instant.EPOCH;
                    if (eStart.isAfter(bStart)) {
                        best = entry;
                    }
                }
            }
        }
        return best;
    }

    static boolean isAllowedLogPath(Path file, Path workDir, Path kompileHome) {
        if (file == null) return false;
        try {
            Path normalized = file.toAbsolutePath().normalize();
            Path workKompile = workDir.resolve(".kompile").toAbsolutePath().normalize();
            Path homeRoot = kompileHome.toAbsolutePath().normalize();
            return normalized.startsWith(workKompile) || normalized.startsWith(homeRoot);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void printJson(ObjectNode node) throws IOException {
        System.out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
    }

    static int failJson(boolean json, String message) {
        if (json) {
            ObjectNode err = MAPPER.createObjectNode();
            err.put("ok", false);
            err.put("error", message == null ? "Unknown error" : message);
            try {
                printJson(err);
            } catch (IOException ignored) {
                System.err.println(message);
            }
        } else {
            System.err.println("Error: " + message);
        }
        return 1;
    }

    static String readPayload(Path file, String inlineJson) throws IOException {
        if (file != null) {
            return Files.readString(file, StandardCharsets.UTF_8);
        }
        if (inlineJson != null && !inlineJson.isBlank()) {
            return inlineJson;
        }
        throw new IllegalArgumentException("Either --file or --json-body is required");
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    // ── Subcommand: list ────────────────────────────────────────────────────

    @CommandLine.Command(name = "list", description = "List background processes, active agent sessions, and registered instances")
    static class ListCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--state", defaultValue = "all", description = "Filter state: all|running|completed|failed|killed")
        String stateFilter;

        @CommandLine.Option(names = "--kind", defaultValue = "all", description = "Filter kind: all|command|subagent|watcher")
        String kindFilter;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                List<ProcessCoordEntry> allProcs = coordinator.queryProcesses();
                List<AgentEntry> agents = coordinator.queryAgents();
                List<InstanceInfo> instances = InstanceRegistry.listAll();

                allProcs.sort(Comparator
                        .comparing((ProcessCoordEntry e) -> !"RUNNING".equalsIgnoreCase(e.getState()))
                        .thenComparing(e -> e.getStartedAt() != null ? e.getStartedAt() : Instant.EPOCH, Comparator.reverseOrder()));
                agents.sort(Comparator.comparing(AgentEntry::getDepth)
                        .thenComparing(e -> e.getStartedAt() != null ? e.getStartedAt() : Instant.EPOCH, Comparator.reverseOrder()));

                int totalProcs = allProcs.size();
                int runningProcs = 0;
                int completedProcs = 0;
                int failedProcs = 0;
                int killedProcs = 0;
                int activeSubagents = 0;
                int monitoredCount = 0;

                String wantedState = stateFilter == null ? "all" : stateFilter.trim().toLowerCase(Locale.ROOT);
                String wantedKind = kindFilter == null ? "all" : kindFilter.trim().toLowerCase(Locale.ROOT);

                List<ProcessCoordEntry> filtered = new ArrayList<>();
                for (ProcessCoordEntry entry : allProcs) {
                    String st = safe(entry.getState()).toLowerCase(Locale.ROOT);
                    String k = effectiveKind(entry);
                    if ("running".equals(st)) {
                        runningProcs++;
                        if ("subagent".equals(k)) activeSubagents++;
                    } else if ("completed".equals(st)) {
                        completedProcs++;
                    } else if ("failed".equals(st) || "lost".equals(st)) {
                        failedProcs++;
                    } else if ("killed".equals(st)) {
                        killedProcs++;
                    }
                    if (entry.isMonitored() && "running".equals(st)) {
                        monitoredCount++;
                    }

                    boolean stateOk = "all".equals(wantedState) || st.equals(wantedState)
                            || ("failed".equals(wantedState) && "lost".equals(st));
                    boolean kindOk = "all".equals(wantedKind)
                            || ("watcher".equals(wantedKind) && ("judge".equals(k) || "enforcer".equals(k)))
                            || k.equals(wantedKind);
                    if (stateOk && kindOk) {
                        filtered.add(entry);
                    }
                }

                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("workingDirectory", workDir.toString());
                ObjectNode summary = out.putObject("summary");
                summary.put("totalProcesses", totalProcs);
                summary.put("runningProcesses", runningProcs);
                summary.put("completedProcesses", completedProcs);
                summary.put("failedProcesses", failedProcs);
                summary.put("killedProcesses", killedProcs);
                summary.put("activeSubagents", activeSubagents);
                summary.put("activeAgents", agents.size());
                summary.put("monitoredCount", monitoredCount);
                summary.put("registeredInstances", instances.size());

                ArrayNode procsArr = out.putArray("processes");
                for (ProcessCoordEntry entry : filtered) {
                    procsArr.add(processToJson(entry));
                }
                ArrayNode agentsArr = out.putArray("agents");
                for (AgentEntry agent : agents) {
                    agentsArr.add(agentToJson(agent));
                }
                ArrayNode instArr = out.putArray("instances");
                for (InstanceInfo info : instances) {
                    instArr.add(instanceToJson(info));
                }

                if (json) {
                    printJson(out);
                } else {
                    System.out.printf("Processes (%d running / %d total), Active agents: %d, Instances: %d%n",
                            runningProcs, totalProcs, agents.size(), instances.size());
                    for (ProcessCoordEntry entry : filtered) {
                        System.out.printf("  %-10s %-10s pid=%-7d %-10s %s%n",
                                entry.getProcessId(), entry.getState(), entry.getPid(),
                                effectiveKind(entry), safe(entry.getDescription()));
                    }
                }
                return 0;
            } finally {
                coordinator.shutdown();
            }
        }
    }

    // ── Subcommand: output ──────────────────────────────────────────────────

    @CommandLine.Command(name = "output", description = "Read tailed log output for a background process")
    static class OutputCmd implements Callable<Integer> {

        @CommandLine.Parameters(index = "0", description = "Process ID (e.g. proc-001 or sessionId/proc-001)")
        String processId;

        @CommandLine.Option(names = "--session-id", description = "Optional owning session ID")
        String sessionId;

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--tail", defaultValue = "120", description = "Number of trailing log lines to return")
        int tailLines;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            Path kompileHome = resolveKompileHome(home);
            int boundedTail = Math.max(10, Math.min(tailLines, 2000));
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                ProcessCoordEntry entry = findProcess(coordinator.queryProcesses(), processId, sessionId);
                if (entry == null) {
                    return failJson(json, "Process not found: " + processId);
                }
                String output = "";
                long fileBytes = 0L;
                String rawPath = entry.getOutputFile();
                if (rawPath != null && !rawPath.isBlank()) {
                    Path logPath = Path.of(rawPath);
                    if (!isAllowedLogPath(logPath, workDir, kompileHome)) {
                        return failJson(json, "Process output path is outside managed Kompile directories");
                    }
                    if (Files.isRegularFile(logPath)) {
                        fileBytes = Files.size(logPath);
                        output = BackgroundProcessManager.readOutputFile(logPath, boundedTail);
                    }
                }
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("processId", safe(entry.getProcessId()));
                out.put("sessionId", safe(entry.getSessionId()));
                out.put("state", safe(entry.getState()));
                out.put("pid", entry.getPid());
                out.put("alive", isPidAlive(entry.getPid()));
                if (entry.getExitCode() != null) out.put("exitCode", entry.getExitCode());
                else out.putNull("exitCode");
                out.put("outputFile", safe(rawPath));
                out.put("fileBytes", fileBytes);
                out.put("tailLines", boundedTail);
                out.put("output", output);
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(output);
                }
                return 0;
            } finally {
                coordinator.shutdown();
            }
        }
    }

    // ── Subcommand: kill ────────────────────────────────────────────────────

    @CommandLine.Command(name = "kill", description = "Terminate a managed background process by ID")
    static class KillCmd implements Callable<Integer> {

        @CommandLine.Parameters(index = "0", description = "Process ID (e.g. proc-001 or sessionId/proc-001)")
        String processId;

        @CommandLine.Option(names = "--session-id", description = "Optional owning session ID")
        String sessionId;

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--force", description = "Escalate immediately to forceful termination")
        boolean force;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                ProcessCoordEntry entry = findProcess(coordinator.queryProcesses(), processId, sessionId);
                if (entry == null) {
                    return failJson(json, "Process not found: " + processId);
                }
                String prevState = safe(entry.getState());
                long pid = entry.getPid();
                long selfPid = ProcessHandle.current().pid();
                if (pid <= 1 || pid == selfPid) {
                    return failJson(json, "Refusing to kill unsafe or self PID: " + pid);
                }

                boolean killed = false;
                String message;
                Optional<ProcessHandle> handleOpt = ProcessHandle.of(pid);
                if (handleOpt.isEmpty() || !handleOpt.get().isAlive()) {
                    message = "Process " + entry.getProcessId() + " (PID " + pid + ") is no longer running.";
                    if ("RUNNING".equalsIgnoreCase(prevState)) {
                        coordinator.updateForeignProcessState(entry.getSessionId(), entry.getProcessId(),
                                "KILLED", Instant.now(), null);
                    }
                } else {
                    ProcessHandle handle = handleOpt.get();
                    List<ProcessHandle> descendants = handle.descendants().toList();
                    for (ProcessHandle child : descendants) {
                        if (force) child.destroyForcibly();
                        else child.destroy();
                    }
                    if (force) handle.destroyForcibly();
                    else handle.destroy();

                    long deadline = System.currentTimeMillis() + 500L;
                    while (handle.isAlive() && System.currentTimeMillis() < deadline) {
                        Thread.sleep(50L);
                    }
                    if (handle.isAlive()) {
                        for (ProcessHandle child : handle.descendants().toList()) {
                            child.destroyForcibly();
                        }
                        handle.destroyForcibly();
                        Thread.sleep(100L);
                    }
                    killed = !handle.isAlive();
                    coordinator.updateForeignProcessState(entry.getSessionId(), entry.getProcessId(),
                            "KILLED", Instant.now(), null);
                    message = killed
                            ? "Terminated process " + entry.getProcessId() + " (PID " + pid + ")."
                            : "Sent termination signal to process " + entry.getProcessId() + " (PID " + pid + "); process is still exiting.";
                }

                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("processId", safe(entry.getProcessId()));
                out.put("sessionId", safe(entry.getSessionId()));
                out.put("pid", pid);
                out.put("killed", killed);
                out.put("previousState", prevState);
                out.put("state", "KILLED");
                out.put("message", message);
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(message);
                }
                return 0;
            } finally {
                coordinator.shutdown();
            }
        }
    }

    // ── Subcommand: cleanup ─────────────────────────────────────────────────

    @CommandLine.Command(name = "cleanup", description = "Evict stale process/agent coordination entries and dead instances")
    static class CleanupCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                int evictedEntries = coordinator.evictStale();
                List<InstanceInfo> evictedInstances = InstanceRegistry.gcDeadInstances();
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("evictedEntries", evictedEntries);
                out.put("evictedInstances", evictedInstances.size());
                out.put("message", "Evicted " + evictedEntries + " stale coordination entries and "
                        + evictedInstances.size() + " dead instance records.");
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(out.path("message").asText());
                }
                return 0;
            } finally {
                coordinator.shutdown();
            }
        }
    }

    // ── Subcommand: config ──────────────────────────────────────────────────

    @CommandLine.Command(name = "config", description = "Show global process runtime/concurrency limits")
    static class ConfigCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path kompileHome = resolveKompileHome(home);
            try {
                ObjectNode out = ProcessLimitsConfig.readGlobalJson(kompileHome);
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(ProcessLimitsConfig.command("global show", null));
                }
                return 0;
            } catch (Exception e) {
                return failJson(json, e.getMessage());
            }
        }
    }

    // ── Subcommand: config-set ──────────────────────────────────────────────

    @CommandLine.Command(name = "config-set", description = "Update global process runtime/concurrency limits from JSON")
    static class ConfigSetCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--file", description = "Path to JSON file with process limits")
        Path file;

        @CommandLine.Option(names = "--json-body", description = "Inline JSON object with process limits")
        String jsonBody;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path kompileHome = resolveKompileHome(home);
            try {
                String payload = readPayload(file, jsonBody);
                JsonNode draft = MAPPER.readTree(payload);
                ObjectNode saved = ProcessLimitsConfig.saveGlobalJson(kompileHome, draft);
                saved.put("message", "Global process limits saved.");
                if (json) {
                    printJson(saved);
                } else {
                    System.out.println("Global process limits saved to " + saved.path("path").asText());
                }
                return 0;
            } catch (Exception e) {
                return failJson(json, e.getMessage());
            }
        }
    }

    // ── Subcommand: subagents ───────────────────────────────────────────────

    @CommandLine.Command(name = "subagents", description = "List subagent types, active children, saved durable children, breakdowns, and policy")
    static class SubagentsCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            Path kompileHome = resolveKompileHome(home);
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.put("workingDirectory", workDir.toString());

                // 1. Registered subagent types (built-in + custom).
                AgentRegistry registry = new AgentRegistry();
                new CustomAgentLoader(workDir).loadAll().values().forEach(registry::register);
                ArrayNode typesArr = out.putArray("types");
                registry.getSubagents().stream()
                        .sorted(Comparator.comparing(AgentConfig::getName))
                        .forEach(agent -> {
                            ObjectNode row = typesArr.addObject();
                            row.put("name", safe(agent.getName()));
                            row.put("displayName", safe(agent.getDisplayName()));
                            row.put("description", safe(agent.getDescription()));
                            row.put("custom", agent.isCustom());
                            row.put("canSpawnSubagents", agent.canSpawnSubagents());
                            row.put("modelHint", safe(agent.getModelHint()));
                            row.put("provider", safe(agent.getProviderOverride()));
                            row.put("model", safe(agent.getModelOverride()));
                            row.put("thinking", safe(agent.getThinkingOverride()));
                            row.put("roleName", safe(agent.getRoleName()));
                            if (agent.getTokenBudget() != null) row.put("tokenBudget", agent.getTokenBudget());
                            else row.putNull("tokenBudget");
                            if (agent.getCostBudgetUsd() != null) row.put("costBudgetUsd", agent.getCostBudgetUsd());
                            else row.putNull("costBudgetUsd");
                        });

                // 2. Active & recent subagent processes from coordination state.
                ArrayNode activeProcsArr = out.putArray("activeProcesses");
                for (ProcessCoordEntry entry : coordinator.queryProcesses()) {
                    if (isSubagentProcess(entry)) {
                        activeProcsArr.add(processToJson(entry));
                    }
                }

                // 3. Active child agent sessions (depth > 0 or has parentSessionId).
                ArrayNode activeAgentsArr = out.putArray("activeAgents");
                for (AgentEntry agent : coordinator.queryAgents()) {
                    if (agent.getDepth() > 0 || (agent.getParentSessionId() != null && !agent.getParentSessionId().isBlank())) {
                        activeAgentsArr.add(agentToJson(agent));
                    }
                }

                // 4. Saved durable child conversations for this project.
                SubagentResumeService resumeService = new SubagentResumeService(
                        kompileHome.resolve("conversations"), MAPPER);
                ArrayNode savedArr = out.putArray("saved");
                for (SubagentResumeService.Summary row : resumeService.list(workDir)) {
                    ObjectNode child = savedArr.addObject();
                    child.put("sessionId", safe(row.sessionId()));
                    child.put("name", safe(row.name()));
                    child.put("agentType", safe(row.agentType()));
                    child.put("parentSession", safe(row.parentSession()));
                    child.put("model", safe(row.model()));
                    child.put("lastActivity", safe(row.lastActivity()));
                    child.put("lastModified", row.lastModified());
                    child.put("locked", resumeService.isLocked(row.sessionId()));
                }

                // 5. Recent subagent token breakdowns for this project.
                ArrayNode breakdownsArr = out.putArray("breakdowns");
                for (ObjectNode b : SubagentBreakdown.summariesForProject(workDir, 30)) {
                    breakdownsArr.add(b);
                }

                // 6. Authoritative subagent policy & harness limits.
                try {
                    out.set("config", WebHarnessSettings.subagents());
                } catch (IOException unreadable) {
                    out.putObject("config").put("error", unreadable.getMessage());
                }

                if (json) {
                    printJson(out);
                } else {
                    System.out.printf("Subagent types: %d, Active subagent processes: %d, Saved durable children: %d, Breakdowns: %d%n",
                            typesArr.size(), activeProcsArr.size(), savedArr.size(), breakdownsArr.size());
                }
                return 0;
            } finally {
                coordinator.shutdown();
            }
        }
    }

    // ── Subcommand: subagent-show ───────────────────────────────────────────

    @CommandLine.Command(name = "subagent-show", description = "Show bounded plain transcript history for a saved durable child")
    static class SubagentShowCmd implements Callable<Integer> {

        @CommandLine.Parameters(index = "0", description = "Durable child session ID (subagent-...)")
        String sessionId;

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            if (sessionId == null || !DURABLE_CHILD_ID.matcher(sessionId.trim()).matches()) {
                return failJson(json, "Invalid durable child session ID");
            }
            String id = sessionId.trim();
            Path workDir = resolveWorkDir(workingDir);
            Path kompileHome = resolveKompileHome(home);
            Path conversations = kompileHome.resolve("conversations");
            SubagentResumeService resumeService = new SubagentResumeService(conversations, MAPPER);

            // Enforce project scoping: only children created in this project are readable.
            SubagentResumeService.Summary matched = null;
            for (SubagentResumeService.Summary row : resumeService.list(workDir)) {
                if (id.equals(row.sessionId())) {
                    matched = row;
                    break;
                }
            }
            if (matched == null) {
                return failJson(json, "Saved durable child not found in this project: " + id);
            }

            var turns = KompileTranscriptFormat.readTurns(conversations.resolve(id + ".txt"));
            ArrayDeque<ObjectNode> recent = new ArrayDeque<>();
            int remaining = MAX_HISTORY_CHARS;
            for (int i = turns.size() - 1; i >= 0 && recent.size() < MAX_HISTORY_TURNS && remaining > 0; i--) {
                var turn = turns.get(i);
                if (!Set.of("user", "assistant").contains(turn.role())) continue;
                String text = turn.content() == null ? "" : turn.content();
                if (text.length() > remaining) {
                    text = text.substring(text.length() - remaining);
                }
                remaining -= text.length();
                recent.addFirst(MAPPER.createObjectNode().put("role", turn.role()).put("content", text));
            }

            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("sessionId", id);
            out.put("name", safe(matched.name()));
            out.put("agentType", safe(matched.agentType()));
            out.put("parentSession", safe(matched.parentSession()));
            out.put("model", safe(matched.model()));
            out.put("lastActivity", safe(matched.lastActivity()));
            out.put("lastModified", matched.lastModified());
            out.put("locked", resumeService.isLocked(id));
            ArrayNode history = out.putArray("history");
            recent.forEach(history::add);

            String breakdown = SubagentBreakdown.commandForProject(id, workDir);
            if (breakdown != null && !breakdown.startsWith("No breakdown")) {
                out.put("breakdown", breakdown);
            } else {
                out.putNull("breakdown");
            }

            if (json) {
                printJson(out);
            } else {
                for (ObjectNode turn : recent) {
                    System.out.println("[" + turn.path("role").asText() + "] " + turn.path("content").asText());
                }
            }
            return 0;
        }
    }

    // ── Subcommand: subagent-breakdown ──────────────────────────────────────

    @CommandLine.Command(name = "subagent-breakdown", description = "Render token/context breakdown for a project subagent")
    static class SubagentBreakdownCmd implements Callable<Integer> {

        @CommandLine.Parameters(index = "0", defaultValue = "latest", description = "Subagent ID, prefix, or 'latest'")
        String subagentId;

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            String target = subagentId == null || subagentId.isBlank() ? "latest" : subagentId.trim();
            String report = SubagentBreakdown.commandForProject(target, workDir);
            ObjectNode out = MAPPER.createObjectNode();
            boolean found = report != null && !report.startsWith("No breakdown") && !report.startsWith("No subagent breakdowns");
            out.put("ok", found);
            out.put("id", target);
            out.put("report", report == null ? "" : report);
            if (!found) {
                out.put("error", report == null ? "Breakdown not found" : report);
            }
            if (json) {
                printJson(out);
            } else {
                System.out.println(report);
            }
            return found ? 0 : 1;
        }
    }

    // ── Subcommand: subagent-config-save ────────────────────────────────────

    @CommandLine.Command(name = "subagent-config-save", description = "Validate and save subagent concurrency, bans, and harness limits")
    static class SubagentConfigSaveCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--file", description = "Path to JSON file matching WebHarnessSettings subagent-config save schema")
        Path file;

        @CommandLine.Option(names = "--json-body", description = "Inline JSON object matching WebHarnessSettings subagent-config save schema")
        String jsonBody;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            try {
                String payload = readPayload(file, jsonBody);
                WebCommandResolver.Resolution res = WebHarnessSettings.subagents("save " + payload);
                boolean ok = res.status() == WebCommandResolver.Status.COMPLETED;
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", ok);
                out.put("message", safe(res.text()));
                if (!ok) {
                    out.put("error", safe(res.text()));
                }
                if (res.data() != null) {
                    out.set("config", res.data());
                }
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(res.text());
                }
                return ok ? 0 : 1;
            } catch (Exception e) {
                return failJson(json, e.getMessage());
            }
        }
    }

    // ── Subcommand: enforcers ───────────────────────────────────────────────

    @CommandLine.Command(name = "enforcers", description = "Show process enforcer and build enforcer configuration")
    static class EnforcersCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path kompileHome = resolveKompileHome(home);
            try {
                Path procPath = ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.processPath(kompileHome);
                Path buildPath = ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.buildPath(kompileHome);
                ObjectNode proc = WebHarnessSettings.commandEnforcerSnapshot(CommandEnforcerCommands.Kind.PROCESS, procPath);
                ObjectNode build = WebHarnessSettings.commandEnforcerSnapshot(CommandEnforcerCommands.Kind.BUILD, buildPath);
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", true);
                out.set("processEnforcer", proc);
                out.set("buildEnforcer", build);
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.PROCESS, procPath, "status"));
                    System.out.println();
                    System.out.println(CommandEnforcerCommands.command(CommandEnforcerCommands.Kind.BUILD, buildPath, "status"));
                }
                return 0;
            } catch (Exception e) {
                return failJson(json, e.getMessage());
            }
        }
    }

    // ── Subcommand: enforcer-save ───────────────────────────────────────────

    @CommandLine.Command(name = "enforcer-save", description = "Validate and save process or build enforcer configuration")
    static class EnforcerSaveCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--kind", required = true, description = "Enforcer kind: process or build")
        String kind;

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--file", description = "Path to JSON file with {enabled, bannedPatterns}")
        Path file;

        @CommandLine.Option(names = "--json-body", description = "Inline JSON object with {enabled, bannedPatterns}")
        String jsonBody;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            try {
                CommandEnforcerCommands.Kind resolvedKind;
                String normalized = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
                if ("process".equals(normalized)) {
                    resolvedKind = CommandEnforcerCommands.Kind.PROCESS;
                } else if ("build".equals(normalized)) {
                    resolvedKind = CommandEnforcerCommands.Kind.BUILD;
                } else {
                    throw new IllegalArgumentException("Unsupported enforcer kind: " + kind + " (expected process or build)");
                }
                Path kompileHome = resolveKompileHome(home);
                Path targetPath = resolvedKind == CommandEnforcerCommands.Kind.BUILD
                        ? ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.buildPath(kompileHome)
                        : ai.kompile.cli.main.chat.enforcer.CommandEnforcerConfig.processPath(kompileHome);
                String payload = readPayload(file, jsonBody);
                WebCommandResolver.Resolution res = WebHarnessSettings.commandEnforcer(
                        resolvedKind, targetPath, "save " + payload);
                boolean ok = res.status() == WebCommandResolver.Status.COMPLETED;
                ObjectNode out = MAPPER.createObjectNode();
                out.put("ok", ok);
                out.put("message", safe(res.text()));
                if (!ok) {
                    out.put("error", safe(res.text()));
                }
                if (res.data() != null) {
                    out.set("config", res.data());
                }
                if (json) {
                    printJson(out);
                } else {
                    System.out.println(res.text());
                }
                return ok ? 0 : 1;
            } catch (Exception e) {
                return failJson(json, e.getMessage());
            }
        }
    }

    // ── Subcommand: logs ────────────────────────────────────────────────────

    @CommandLine.Command(name = "logs", description = "List managed process and runtime log files")
    static class LogsCmd implements Callable<Integer> {

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--scope", defaultValue = "all",
                description = "Log scope: all|project-process|global-process|runtime|subprocess|lsp")
        String scope;

        @CommandLine.Option(names = "--peer", defaultValue = "local",
                description = "Host target: local | all | peers | <registered-peer-name>")
        String peer;

        @CommandLine.Option(names = "--query", description = "Filter by log ID, filename, session, or description")
        String query;

        @CommandLine.Option(names = "--offset", defaultValue = "0", description = "0-based pagination offset")
        int offset;

        @CommandLine.Option(names = "--limit", defaultValue = "50", description = "Max log files to return")
        int limit;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            Path kompileHome = resolveKompileHome(home);
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                ObjectNode listed = PeerLogClient.listFederatedLogs(
                        kompileHome, workDir, peer, scope, query, offset, limit, coordinator);
                if (json) {
                    printJson(listed);
                } else {
                    System.out.println(ProcessLogBrowser.formatLogList(listed));
                }
                return 0;
            } catch (IllegalArgumentException | IOException e) {
                return failJson(json, e.getMessage());
            } finally {
                coordinator.shutdown();
            }
        }
    }

    // ── Subcommand: log ─────────────────────────────────────────────────────

    @CommandLine.Command(name = "log", description = "Tail, page, search, or regex-grep a managed process/runtime log")
    static class LogCmd implements Callable<Integer> {

        @CommandLine.Parameters(index = "0", description = "Log ID (e.g. project:<session>/proc-001.log, runtime:peer-listener.log) or process ID")
        String logId;

        @CommandLine.Option(names = "--mode", defaultValue = "tail", description = "Read mode: tail|read|search|grep")
        String mode;

        @CommandLine.Option(names = "--offset", defaultValue = "1", description = "1-based start line (read/search/grep)")
        long offset;

        @CommandLine.Option(names = "--limit", defaultValue = "200", description = "Max lines for read mode")
        int limit;

        @CommandLine.Option(names = "--tail", defaultValue = "150", description = "Trailing lines for tail mode")
        int tailLines;

        @CommandLine.Option(names = "--query", description = "Literal text for search mode")
        String query;

        @CommandLine.Option(names = "--pattern", description = "Java regex for grep mode")
        String pattern;

        @CommandLine.Option(names = "--case-insensitive", description = "Override case sensitivity (true/false)")
        Boolean caseInsensitive;

        @CommandLine.Option(names = "--context", defaultValue = "0", description = "Context lines around matches (search/grep)")
        int contextLines;

        @CommandLine.Option(names = "--max-matches", defaultValue = "100", description = "Max matches to show (search/grep)")
        int maxMatches;

        @CommandLine.Option(names = "--working-dir", description = "Project working directory")
        String workingDir;

        @CommandLine.Option(names = "--peer", description = "Optional paired peer name (or pass peer:<name>/<logId>)")
        String peer;

        @CommandLine.Option(names = "--home", description = "Kompile home override")
        String home;

        @CommandLine.Option(names = "--json", description = "Emit machine-readable JSON")
        boolean json;

        @CommandLine.Option(names = "--raw-stdout", description = "Stream the complete unmodified raw log file to stdout")
        boolean rawStdout;

        @Override
        public Integer call() throws Exception {
            Path workDir = resolveWorkDir(workingDir);
            Path kompileHome = resolveKompileHome(home);
            CoordinationStateManager coordinator = CoordinationStateManager.forCli(workDir);
            try {
                String targetPeer = peer == null ? "" : peer.trim();
                String targetLogId = logId;
                var parsedPeerRef = PeerLogClient.parsePeerLogId(logId);
                if (parsedPeerRef.isPresent()) {
                    targetPeer = parsedPeerRef.get().peer();
                    targetLogId = parsedPeerRef.get().remoteLogId();
                }
                if (rawStdout) {
                    if (!targetPeer.isEmpty() && !"local".equalsIgnoreCase(targetPeer)) {
                        PeerLogClient.streamPeerLog(kompileHome, targetPeer, targetLogId, System.out);
                    } else {
                        ProcessLogBrowser.LogEntry target = ProcessLogBrowser.resolveLogTarget(
                                workDir, kompileHome, targetLogId, coordinator, null);
                        if (target == null) {
                            throw new IOException("Process log not found: " + targetLogId);
                        }
                        if (target.filePath() != null
                                && Files.isRegularFile(target.filePath(), LinkOption.NOFOLLOW_LINKS)) {
                            Files.copy(target.filePath(), System.out);
                            System.out.flush();
                        }
                    }
                    return 0;
                }
                ObjectNode res = (!targetPeer.isEmpty() && !"local".equalsIgnoreCase(targetPeer))
                        ? PeerLogClient.readPeerLog(
                                kompileHome, targetPeer, targetLogId, mode, offset, limit, tailLines,
                                query, pattern, caseInsensitive, contextLines, maxMatches)
                        : ProcessLogBrowser.readLog(
                                workDir, kompileHome, targetLogId, mode, offset, limit, tailLines,
                                query, pattern, caseInsensitive, contextLines, maxMatches, coordinator, null);
                if (json) {
                    printJson(res);
                } else {
                    System.out.println(ProcessLogBrowser.formatLogRead(res));
                }
                return 0;
            } catch (IllegalArgumentException | IOException e) {
                return failJson(json, e.getMessage());
            } finally {
                coordinator.shutdown();
            }
        }
    }
}
