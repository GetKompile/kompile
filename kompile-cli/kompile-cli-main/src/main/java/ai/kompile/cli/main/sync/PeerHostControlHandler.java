/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.common.routing.CompanionModuleDetector;
import ai.kompile.cli.common.routing.WebHarnessLauncher;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.ComputerBackend;
import ai.kompile.cli.main.chat.tools.ComputerReplayStore;
import ai.kompile.cli.main.chat.tools.ComputerTool;
import ai.kompile.cli.main.chat.tools.ComputerUseEvent;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.AgentEntry;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.ProcessCoordEntry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side opt-in host-control handler for {@link PeerServer}.
 *
 * <p>Disabled by default (fail-closed). When a desktop Kompile peer starts its listener with
 * {@code --allow-host-control} (or {@code allowHostControl=true}), authenticated mTLS peers
 * (including Kompile Chat Local mobile apps) can inspect/manage host background processes,
 * view/edit process &amp; build enforcers, drive bounded remote terminal sessions, and
 * detect/launch companion webapps ({@code contextual-intelligence}, {@code coding-tools}).</p>
 */
public final class PeerHostControlHandler {

    public static final String OP_HOST_PROCESSES = "peer_host_processes";
    public static final String OP_HOST_ENFORCERS = "peer_host_enforcers";
    public static final String OP_HOST_TERMINAL = "peer_host_terminal";
    public static final String OP_HOST_COMPANIONS = "peer_host_companions";
    public static final String OP_HOST_COMPUTER = "peer_host_computer";

    /** Optional test hook for injecting a deterministic ComputerBackend in headless unit tests. */
    private static volatile ComputerBackend testComputerBackendOverride;

    static void setTestComputerBackendOverride(ComputerBackend backend) {
        testComputerBackendOverride = backend;
    }

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_TERMINAL_SESSIONS = 8;
    private static final int MAX_TRANSCRIPT_LINES = 2000;
    private static final int MAX_OUTPUT_LINES = 2000;
    private static final String PROCESS_LIMITS_FILE = "process-limits.json";

    private static final Map<String, RemoteTerminalSession> TERMINAL_SESSIONS = new ConcurrentHashMap<>();

    private final Path kompileHome;
    private final Path projectDir;
    private final CoordinationStateManager coordination;
    private final boolean allowHostControl;

    public PeerHostControlHandler(
            Path kompileHome,
            Path projectDir,
            CoordinationStateManager coordination,
            boolean allowHostControl) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.projectDir = projectDir == null ? this.kompileHome : projectDir.toAbsolutePath().normalize();
        this.coordination = coordination;
        this.allowHostControl = allowHostControl;
    }

    public static boolean isHostControlOp(String op) {
        return OP_HOST_PROCESSES.equals(op)
                || OP_HOST_ENFORCERS.equals(op)
                || OP_HOST_TERMINAL.equals(op)
                || OP_HOST_COMPANIONS.equals(op)
                || OP_HOST_COMPUTER.equals(op);
    }

    public ObjectNode handle(JsonNode request) throws IOException {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        if (!allowHostControl) {
            return SyncProtocol.error(id,
                    "Remote peer host control is disabled on this listener. "
                            + "Restart the peer listener with --allow-host-control (or allowHostControl=true) to enable it.");
        }
        return switch (op) {
            case OP_HOST_PROCESSES -> handleProcesses(id, request);
            case OP_HOST_ENFORCERS -> handleEnforcers(id, request);
            case OP_HOST_TERMINAL -> handleTerminal(id, request);
            case OP_HOST_COMPANIONS -> handleCompanions(id, request);
            case OP_HOST_COMPUTER -> handleComputer(id, request);
            default -> SyncProtocol.error(id, "Unsupported host-control operation: " + op);
        };
    }

    // ── Processes ─────────────────────────────────────────────────────────────

    private ObjectNode handleProcesses(int id, JsonNode request) throws IOException {
        String subAction = request.path("subAction").asText("list").trim().toLowerCase(Locale.ROOT);
        return switch (subAction) {
            case "list" -> listProcesses(id, request);
            case "output" -> readProcessOutput(id, request);
            case "kill" -> killProcess(id, request);
            case "cleanup" -> cleanupProcesses(id);
            case "config_get" -> getProcessConfig(id);
            case "config_set" -> setProcessConfig(id, request);
            default -> throw new IllegalArgumentException("Unknown host_processes subAction: " + subAction);
        };
    }

    private ObjectNode listProcesses(int id, JsonNode request) {
        String stateFilter = request.path("state").asText("all").trim().toLowerCase(Locale.ROOT);
        String kindFilter = request.path("kind").asText("all").trim().toLowerCase(Locale.ROOT);
        ObjectNode response = SyncProtocol.ok(id);
        response.put("hostname", KompileHomeIdentity.localHostname());
        response.put("workingDirectory", projectDir.toString());

        ArrayNode procs = response.putArray("processes");
        int running = 0;
        int total = 0;
        if (coordination != null) {
            List<ProcessCoordEntry> entries = coordination.queryProcesses();
            for (ProcessCoordEntry entry : entries) {
                String state = entry.getState() == null ? "unknown" : entry.getState().toLowerCase(Locale.ROOT);
                String kind = entry.getKind() == null || entry.getKind().isBlank()
                        ? "command"
                        : entry.getKind().toLowerCase(Locale.ROOT);
                boolean alive = entry.getPid() > 1 && ProcessHandle.of(entry.getPid()).map(ProcessHandle::isAlive).orElse(false);
                if ("running".equals(state) && !alive && entry.getPid() > 1) {
                    state = "completed";
                }
                total++;
                if ("running".equals(state)) {
                    running++;
                }
                if (!"all".equals(stateFilter) && !stateFilter.equals(state)) {
                    continue;
                }
                if (!"all".equals(kindFilter) && !kindFilter.equals(kind)) {
                    continue;
                }
                ObjectNode item = procs.addObject();
                item.put("processId", safe(entry.getProcessId()));
                item.put("sessionId", safe(entry.getSessionId()));
                item.put("agentName", safe(entry.getAgentName()));
                item.put("kind", kind);
                item.put("state", state);
                item.put("pid", entry.getPid());
                item.put("command", safe(entry.getCommand()));
                item.put("description", safe(entry.getDescription()));
                item.put("outputFile", safe(entry.getOutputFile()));
                if (entry.getStartedAt() != null) {
                    item.put("startedAt", entry.getStartedAt().toString());
                }
                if (entry.getEndedAt() != null) {
                    item.put("endedAt", entry.getEndedAt().toString());
                }
                if (entry.getExitCode() != null) {
                    item.put("exitCode", entry.getExitCode());
                }
            }
        }

        ArrayNode agents = response.putArray("agents");
        if (coordination != null) {
            for (AgentEntry agent : coordination.queryAgents()) {
                agents.addObject()
                        .put("sessionId", safe(agent.getSessionId()))
                        .put("agentName", safe(agent.getAgentName()));
            }
        }

        ArrayNode instances = response.putArray("instances");
        try {
            for (InstanceInfo info : InstanceRegistry.listLive(kompileHome)) {
                ObjectNode node = instances.addObject();
                node.put("name", safe(info.getName()));
                node.put("type", safe(info.getType()));
                node.put("port", info.getPort());
                node.put("pid", info.getPid());
                if (info.getStartedAt() != null) {
                    node.put("startedAt", info.getStartedAt().toString());
                }
            }
        } catch (IOException ignored) {
        }

        ObjectNode summary = response.putObject("summary");
        summary.put("runningProcesses", running);
        summary.put("totalProcesses", total);
        return response;
    }

    private ObjectNode readProcessOutput(int id, JsonNode request) throws IOException {
        String processId = request.path("processId").asText("").trim();
        if (processId.isEmpty()) {
            throw new IllegalArgumentException("processId is required.");
        }
        int tail = Math.max(10, Math.min(request.path("tail").asInt(150), MAX_OUTPUT_LINES));
        ProcessCoordEntry match = findProcess(processId);
        if (match == null) {
            throw new IOException("Process not found: " + processId);
        }
        String outputFile = match.getOutputFile();
        String output = "";
        if (outputFile != null && !outputFile.isBlank()) {
            Path resolved = resolveConfinedOutputPath(Path.of(outputFile));
            if (resolved != null && Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) {
                List<String> lines = Files.readAllLines(resolved, StandardCharsets.UTF_8);
                int start = Math.max(0, lines.size() - tail);
                output = String.join("\n", lines.subList(start, lines.size()));
            }
        }
        ObjectNode response = SyncProtocol.ok(id);
        response.put("processId", processId);
        response.put("state", safe(match.getState()));
        response.put("output", output);
        return response;
    }

    private ObjectNode killProcess(int id, JsonNode request) throws IOException {
        String processId = request.path("processId").asText("").trim();
        if (processId.isEmpty()) {
            throw new IllegalArgumentException("processId is required.");
        }
        ProcessCoordEntry match = findProcess(processId);
        if (match == null) {
            throw new IOException("Process not found: " + processId);
        }
        boolean cancelRequested = false;
        if (coordination != null && match.getSessionId() != null && !match.getSessionId().isBlank()) {
            cancelRequested = coordination.requestProcessCancel(match.getSessionId(), processId, "peer-host-control");
        }
        boolean destroyed = false;
        if (match.getPid() > 1 && match.getPid() != ProcessHandle.current().pid()) {
            Optional<ProcessHandle> handleOpt = ProcessHandle.of(match.getPid());
            if (handleOpt.isPresent() && handleOpt.get().isAlive()) {
                ProcessHandle handle = handleOpt.get();
                handle.descendants().forEach(ProcessHandle::destroy);
                destroyed = handle.destroy();
            }
        }
        if (coordination != null && match.getSessionId() != null) {
            coordination.updateForeignProcessState(match.getSessionId(), processId, "killed", Instant.now(), -1);
        }
        ObjectNode response = SyncProtocol.ok(id);
        response.put("processId", processId);
        response.put("cancelRequested", cancelRequested);
        response.put("destroyed", destroyed);
        return response;
    }

    private ObjectNode cleanupProcesses(int id) {
        int cleaned = 0;
        if (coordination != null) {
            for (ProcessCoordEntry entry : coordination.queryProcesses()) {
                String state = safe(entry.getState()).toLowerCase(Locale.ROOT);
                boolean alive = entry.getPid() > 1 && ProcessHandle.of(entry.getPid()).map(ProcessHandle::isAlive).orElse(false);
                if (!"running".equals(state) || !alive) {
                    if (entry.getProcessId() != null && coordination.unpublishProcess(entry.getProcessId())) {
                        cleaned++;
                    }
                }
            }
        }
        return SyncProtocol.ok(id).put("cleaned", cleaned);
    }

    private ObjectNode getProcessConfig(int id) throws IOException {
        Path file = kompileHome.resolve(PROCESS_LIMITS_FILE);
        ObjectNode cfg = readJsonObjectOrDefault(file);
        if (!cfg.has("enabled")) cfg.put("enabled", true);
        if (!cfg.has("maxRuntimeMinutes")) cfg.put("maxRuntimeMinutes", 0);
        if (!cfg.has("testTimeoutMinutes")) cfg.put("testTimeoutMinutes", 0);
        if (!cfg.has("idleTimeoutMinutes")) cfg.putNull("idleTimeoutMinutes");
        if (!cfg.has("maxConcurrent")) cfg.put("maxConcurrent", 0);
        if (!cfg.has("testPatterns")) cfg.putArray("testPatterns");
        if (!cfg.has("excludePatterns")) cfg.putArray("excludePatterns");
        ObjectNode response = SyncProtocol.ok(id);
        response.set("config", cfg);
        return response;
    }

    private ObjectNode setProcessConfig(int id, JsonNode request) throws IOException {
        Path file = kompileHome.resolve(PROCESS_LIMITS_FILE);
        ObjectNode cfg = readJsonObjectOrDefault(file);
        JsonNode patch = request.has("config") && request.get("config").isObject() ? request.get("config") : request;
        if (patch.has("enabled") && patch.get("enabled").isBoolean()) {
            cfg.put("enabled", patch.get("enabled").asBoolean());
        }
        if (patch.has("maxRuntimeMinutes") && patch.get("maxRuntimeMinutes").isNumber()) {
            cfg.put("maxRuntimeMinutes", Math.max(0L, patch.get("maxRuntimeMinutes").asLong()));
        }
        if (patch.has("testTimeoutMinutes") && patch.get("testTimeoutMinutes").isNumber()) {
            cfg.put("testTimeoutMinutes", Math.max(0L, patch.get("testTimeoutMinutes").asLong()));
        }
        if (patch.has("idleTimeoutMinutes")) {
            if (patch.get("idleTimeoutMinutes").isNull()) {
                cfg.putNull("idleTimeoutMinutes");
            } else if (patch.get("idleTimeoutMinutes").isNumber()) {
                cfg.put("idleTimeoutMinutes", Math.max(0L, patch.get("idleTimeoutMinutes").asLong()));
            }
        }
        if (patch.has("maxConcurrent") && patch.get("maxConcurrent").isNumber()) {
            cfg.put("maxConcurrent", Math.max(0, Math.min(1000, patch.get("maxConcurrent").asInt())));
        }
        if (patch.has("testPatterns") && patch.get("testPatterns").isArray()) {
            cfg.set("testPatterns", patch.get("testPatterns").deepCopy());
        }
        if (patch.has("excludePatterns") && patch.get("excludePatterns").isArray()) {
            cfg.set("excludePatterns", patch.get("excludePatterns").deepCopy());
        }
        writeJsonAtomic(file, cfg);
        ObjectNode response = SyncProtocol.ok(id);
        response.set("config", cfg);
        return response;
    }

    // ── Enforcers ─────────────────────────────────────────────────────────────

    private static final String PROCESS_ENFORCER_REL = "config/process-enforcer-config.json";
    private static final String BUILD_ENFORCER_REL = "config/build-enforcer-config.json";

    private ObjectNode handleEnforcers(int id, JsonNode request) throws IOException {
        String subAction = request.path("subAction").asText("get").trim().toLowerCase(Locale.ROOT);
        return switch (subAction) {
            case "get" -> getEnforcers(id);
            case "set_process" -> saveEnforcer(id, request, kompileHome.resolve(PROCESS_ENFORCER_REL), "process");
            case "set_build" -> saveEnforcer(id, request, kompileHome.resolve(BUILD_ENFORCER_REL), "build");
            default -> throw new IllegalArgumentException("Unknown host_enforcers subAction: " + subAction);
        };
    }

    private ObjectNode getEnforcers(int id) throws IOException {
        ObjectNode response = SyncProtocol.ok(id);
        response.set("process", loadCommandEnforcerJson(kompileHome.resolve(PROCESS_ENFORCER_REL)));
        response.set("build", loadCommandEnforcerJson(kompileHome.resolve(BUILD_ENFORCER_REL)));
        return response;
    }

    private ObjectNode saveEnforcer(int id, JsonNode request, Path path, String kind) throws IOException {
        boolean enabled = request.path("enabled").asBoolean(true);
        ObjectNode saved = MAPPER.createObjectNode();
        saved.put("enabled", enabled);
        ArrayNode patterns = saved.putArray("bannedPatterns");
        JsonNode arr = request.path("bannedPatterns");
        if (arr.isArray()) {
            for (JsonNode item : arr) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    patterns.add(item.asText());
                }
            }
        }
        writeJsonAtomic(path, saved);
        ObjectNode response = SyncProtocol.ok(id);
        response.put("kind", kind);
        response.set(kind, saved);
        return response;
    }

    private static ObjectNode loadCommandEnforcerJson(Path path) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("enabled", true);
        ArrayNode patterns = node.putArray("bannedPatterns");
        if (Files.isRegularFile(path)) {
            JsonNode parsed = MAPPER.readTree(path.toFile());
            if (parsed != null && parsed.isObject()) {
                node.put("enabled", parsed.path("enabled").asBoolean(true));
                JsonNode arr = parsed.path("bannedPatterns");
                if (arr.isArray()) {
                    for (JsonNode item : arr) {
                        if (item.isTextual() && !item.asText().isBlank()) {
                            patterns.add(item.asText());
                        }
                    }
                }
            }
        }
        return node;
    }

    // ── Remote Terminal ───────────────────────────────────────────────────────

    private ObjectNode handleTerminal(int id, JsonNode request) throws IOException {
        String subAction = request.path("subAction").asText("list").trim().toLowerCase(Locale.ROOT);
        return switch (subAction) {
            case "capabilities" -> SyncProtocol.ok(id)
                    .put("supported", true)
                    .put("shell", defaultShell())
                    .put("workingDirectory", projectDir.toString())
                    .put("maxSessions", MAX_TERMINAL_SESSIONS);
            case "list" -> listTerminalSessions(id);
            case "launch" -> launchTerminalSession(id, request);
            case "transcript" -> readTerminalTranscript(id, request);
            case "input" -> sendTerminalInput(id, request);
            case "stop" -> stopTerminalSession(id, request);
            case "remove" -> removeTerminalSession(id, request);
            default -> throw new IllegalArgumentException("Unknown host_terminal subAction: " + subAction);
        };
    }

    private ObjectNode listTerminalSessions(int id) {
        ObjectNode response = SyncProtocol.ok(id);
        ArrayNode arr = response.putArray("sessions");
        TERMINAL_SESSIONS.values().stream()
                .sorted(Comparator.comparing(s -> s.startedAt))
                .forEach(s -> arr.add(s.toSummary()));
        return response;
    }

    private ObjectNode launchTerminalSession(int id, JsonNode request) throws IOException {
        long runningCount = TERMINAL_SESSIONS.values().stream().filter(RemoteTerminalSession::isRunning).count();
        if (runningCount >= MAX_TERMINAL_SESSIONS) {
            throw new IOException("Maximum concurrent remote terminal sessions reached (" + MAX_TERMINAL_SESSIONS + ").");
        }
        String command = request.path("command").asText("").trim();
        String requestedDir = request.path("workingDirectory").asText("").trim();
        Path cwd = requestedDir.isEmpty() ? projectDir : Path.of(requestedDir).toAbsolutePath().normalize();
        if (!Files.isDirectory(cwd)) {
            cwd = projectDir;
        }
        List<String> argv = buildCommandArgv(command);
        ProcessBuilder pb = new ProcessBuilder(argv);
        pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String sessionId = "term-" + UUID.randomUUID().toString().substring(0, 8);
        RemoteTerminalSession session = new RemoteTerminalSession(
                sessionId,
                command.isEmpty() ? defaultShell() : command,
                cwd.toString(),
                proc);
        TERMINAL_SESSIONS.put(sessionId, session);
        session.startReader();
        ObjectNode response = SyncProtocol.ok(id);
        response.set("session", session.toSummary());
        return response;
    }

    private ObjectNode readTerminalTranscript(int id, JsonNode request) throws IOException {
        String sessionId = request.path("sessionId").asText("").trim();
        RemoteTerminalSession session = TERMINAL_SESSIONS.get(sessionId);
        if (session == null) {
            throw new IOException("Terminal session not found: " + sessionId);
        }
        int tail = Math.max(1, Math.min(request.path("tail").asInt(400), MAX_TRANSCRIPT_LINES));
        ObjectNode response = SyncProtocol.ok(id);
        response.put("sessionId", sessionId);
        response.put("running", session.isRunning());
        if (session.exitCode() != null) {
            response.put("exitCode", session.exitCode());
        }
        response.put("transcript", session.tailTranscript(tail));
        response.put("lineCount", session.lineCount());
        return response;
    }

    private ObjectNode sendTerminalInput(int id, JsonNode request) throws IOException {
        String sessionId = request.path("sessionId").asText("").trim();
        RemoteTerminalSession session = TERMINAL_SESSIONS.get(sessionId);
        if (session == null) {
            throw new IOException("Terminal session not found: " + sessionId);
        }
        String input = request.path("input").asText("");
        boolean appendNewline = request.path("newline").asBoolean(true);
        session.writeInput(appendNewline ? input + "\n" : input);
        return SyncProtocol.ok(id).put("sessionId", sessionId).put("sent", true);
    }

    private ObjectNode stopTerminalSession(int id, JsonNode request) throws IOException {
        String sessionId = request.path("sessionId").asText("").trim();
        RemoteTerminalSession session = TERMINAL_SESSIONS.get(sessionId);
        if (session == null) {
            throw new IOException("Terminal session not found: " + sessionId);
        }
        session.stop();
        return SyncProtocol.ok(id).put("sessionId", sessionId).put("stopped", true);
    }

    private ObjectNode removeTerminalSession(int id, JsonNode request) {
        String sessionId = request.path("sessionId").asText("").trim();
        RemoteTerminalSession removed = TERMINAL_SESSIONS.remove(sessionId);
        if (removed != null) {
            removed.stop();
        }
        return SyncProtocol.ok(id).put("sessionId", sessionId).put("removed", removed != null);
    }

    // ── Companions ────────────────────────────────────────────────────────────

    private ObjectNode handleCompanions(int id, JsonNode request) {
        String subAction = request.path("subAction").asText("status").trim().toLowerCase(Locale.ROOT);
        if ("launch".equals(subAction)) {
            String module = request.path("module").asText("").trim();
            String normalized = WebHarnessLauncher.normalizeCompanionModule(module);
            if (normalized == null) {
                throw new IllegalArgumentException(
                        "Unsupported companion module '" + module + "'. Expected 'contextual-intelligence', 'coding-tools', or 'kourier'.");
            }
            WebHarnessLauncher.CompanionLaunchResult res = WebHarnessLauncher.launchCompanionIfNeeded(
                    normalized, Duration.ofSeconds(30));
            ObjectNode response = SyncProtocol.ok(id);
            response.put("ok", res.ok());
            response.put("started", res.started());
            response.put("module", normalized);
            response.put("url", safe(res.url()));
            if (res.error() != null && !res.error().isBlank()) {
                response.put("error", res.error());
            }
            return response;
        }
        CompanionModuleDetector.Status status = CompanionModuleDetector.detect();
        ObjectNode response = SyncProtocol.ok(id);
        response.put("hostname", KompileHomeIdentity.localHostname());
        response.put("contextualIntelligenceInstalled", status.contextualIntelligenceInstalled());
        response.put("contextualIntelligenceRunning", status.contextualIntelligenceRunning());
        response.put("contextualIntelligenceUrl", safe(status.activeContextualIntelligenceUrl()));
        response.put("crawlManagerInstalled", status.crawlManagerInstalled());
        response.put("crawlManagerRunning", status.crawlManagerRunning());
        response.put("crawlUrl", safe(status.activeCrawlManagerUrl()));
        response.put("codingToolsInstalled", status.codingToolsInstalled());
        response.put("codingToolsRunning", status.codingToolsRunning());
        response.put("codingToolsUrl", safe(status.activeCodingToolsUrl()));
        response.put("kourierInstalled", status.kourierInstalled());
        response.put("kourierRunning", status.kourierRunning());
        response.put("kourierUrl", safe(status.activeKourierUrl()));
        response.put("localRuntimeInstalled", status.localRuntimeInstalled());
        response.set("installedModules", MAPPER.valueToTree(status.installedModules()));
        return response;
    }

    // ── Computer (Remote Desktop / Sandbox) ───────────────────────────────────

    private ObjectNode handleComputer(int id, JsonNode request) throws IOException {
        String subAction = request.path("subAction").asText("status").trim().toLowerCase(Locale.ROOT);
        ComputerBackend backend = testComputerBackendOverride != null
                ? testComputerBackendOverride
                : ComputerBackend.createDefault();
        ComputerBackend.BackendStatus st = backend.status();
        ObjectNode response = SyncProtocol.ok(id);
        response.put("hostname", KompileHomeIdentity.localHostname());
        response.put("action", subAction);
        response.put("backend", safe(st.backendName()));
        response.put("available", st.available());
        response.put("sandboxed", st.backendName() != null && st.backendName().startsWith("docker"));
        if (st.screenWidth() > 0) response.put("screenWidth", st.screenWidth());
        if (st.screenHeight() > 0) response.put("screenHeight", st.screenHeight());
        response.put("detail", safe(st.detail()));

        if ("status".equals(subAction)) {
            response.put("output", safe(st.detail()));
            return response;
        }

        ComputerTool tool = new ComputerTool(backend);
        ObjectNode params = MAPPER.createObjectNode();
        params.put("action", subAction);
        var fields = request.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            String k = e.getKey();
            if (!List.of("id", "op", "subAction", "withScreenshot").contains(k)) {
                params.set(k, e.getValue().deepCopy());
            }
        }
        try {
            long startMs = System.currentTimeMillis();
            ToolResult result = tool.execute(params, null);
            long latencyMs = System.currentTimeMillis() - startMs;
            response.put("ok", !result.isError());
            response.put("output", safe(result.getOutput()));
            if (result.isError()) {
                response.put("error", safe(result.getOutput() != null && !result.getOutput().isBlank()
                        ? result.getOutput() : result.getTitle()));
                ComputerReplayStore.recordToolInvocation(
                        null, ComputerUseEvent.Surface.DESKTOP, KompileHomeIdentity.localHostname(),
                        safe(st.backendName()), "peer", subAction, params, result, latencyMs);
                return response;
            }
            ToolResult recordedResult = result;
            if (result.hasImages()) {
                attachImage(response, result.getImages().get(0));
            } else if (request.path("withScreenshot").asBoolean(false)) {
                ToolResult shot = tool.execute(MAPPER.createObjectNode().put("action", "screenshot"), null);
                if (!shot.isError() && shot.hasImages()) {
                    attachImage(response, shot.getImages().get(0));
                    recordedResult = result.withImages(shot.getImages());
                }
            }
            ComputerReplayStore.recordToolInvocation(
                    null, ComputerUseEvent.Surface.DESKTOP, KompileHomeIdentity.localHostname(),
                    safe(st.backendName()), "peer", subAction, params, recordedResult, latencyMs);
            return response;
        } catch (Exception e) {
            throw new IOException("Remote computer action '" + subAction + "' failed: " + e.getMessage(), e);
        }
    }

    private static void attachImage(ObjectNode target, ToolResult.ImageContent img) {
        if (img == null || img.base64Data() == null || img.base64Data().isBlank()) return;
        String mime = (img.mimeType() != null && img.mimeType().toLowerCase(Locale.ROOT).startsWith("image/"))
                ? img.mimeType() : "image/png";
        ObjectNode imgNode = target.putObject("image");
        imgNode.put("mimeType", mime);
        imgNode.put("dataUrl", "data:" + mime + ";base64," + img.base64Data());
        if (img.width() > 0) imgNode.put("width", img.width());
        if (img.height() > 0) imgNode.put("height", img.height());
        if (img.path() != null && !img.path().isBlank()) imgNode.put("path", img.path());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ProcessCoordEntry findProcess(String processId) {
        if (coordination == null) {
            return null;
        }
        for (ProcessCoordEntry entry : coordination.queryProcesses()) {
            if (processId.equals(entry.getProcessId())) {
                return entry;
            }
        }
        return null;
    }

    private Path resolveConfinedOutputPath(Path candidate) {
        Path normalized = candidate.toAbsolutePath().normalize();
        if (normalized.startsWith(kompileHome) || normalized.startsWith(projectDir)) {
            return normalized;
        }
        return null;
    }

    private static ObjectNode readJsonObjectOrDefault(Path file) {
        if (Files.isRegularFile(file)) {
            try {
                JsonNode node = MAPPER.readTree(file.toFile());
                if (node instanceof ObjectNode obj) {
                    return obj;
                }
            } catch (Exception ignored) {
            }
        }
        return MAPPER.createObjectNode();
    }

    private static void writeJsonAtomic(Path target, ObjectNode root) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), "peer-host-", ".tmp");
        try {
            MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), root);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String defaultShell() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "cmd.exe";
        }
        return Files.isExecutable(Path.of("/bin/bash")) ? "/bin/bash" : "/bin/sh";
    }

    private static List<String> buildCommandArgv(String command) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (command == null || command.isBlank()) {
            return os.contains("win") ? List.of("cmd.exe") : List.of(defaultShell());
        }
        return os.contains("win")
                ? List.of("cmd.exe", "/c", command)
                : List.of(defaultShell(), "-lc", command);
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static final class RemoteTerminalSession {
        final String id;
        final String command;
        final String workingDirectory;
        final Instant startedAt = Instant.now();
        private final Process process;
        private final BufferedWriter stdin;
        private final Deque<String> lines = new ArrayDeque<>();

        RemoteTerminalSession(String id, String command, String workingDirectory, Process process) {
            this.id = id;
            this.command = command;
            this.workingDirectory = workingDirectory;
            this.process = process;
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        }

        void startReader() {
            Thread t = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        synchronized (lines) {
                            if (lines.size() >= MAX_TRANSCRIPT_LINES) {
                                lines.removeFirst();
                            }
                            lines.addLast(line);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "peer-remote-term-" + id);
            t.setDaemon(true);
            t.start();
        }

        boolean isRunning() {
            return process.isAlive();
        }

        Integer exitCode() {
            return process.isAlive() ? null : process.exitValue();
        }

        int lineCount() {
            synchronized (lines) {
                return lines.size();
            }
        }

        String tailTranscript(int tail) {
            synchronized (lines) {
                if (lines.isEmpty()) {
                    return "";
                }
                List<String> all = new ArrayList<>(lines);
                int start = Math.max(0, all.size() - tail);
                return String.join("\n", all.subList(start, all.size()));
            }
        }

        void writeInput(String text) throws IOException {
            if (!process.isAlive()) {
                throw new IOException("Terminal session '" + id + "' has already exited.");
            }
            synchronized (stdin) {
                stdin.write(text);
                stdin.flush();
            }
        }

        void stop() {
            process.toHandle().descendants().forEach(ProcessHandle::destroy);
            process.destroy();
        }

        ObjectNode toSummary() {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("id", id);
            node.put("command", command);
            node.put("workingDirectory", workingDirectory);
            node.put("running", isRunning());
            node.put("startedAt", startedAt.toString());
            node.put("lineCount", lineCount());
            Integer ec = exitCode();
            if (ec != null) {
                node.put("exitCode", ec);
            }
            return node;
        }
    }
}
