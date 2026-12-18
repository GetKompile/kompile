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
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AcpClientHandlers;
import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpContent;
import ai.kompile.cli.common.agent.acp.AcpEvent;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.common.agent.acp.AcpSessionUpdate;
import ai.kompile.cli.main.CliProcessLauncher;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import ai.kompile.cli.main.chat.agent.AgyAcpEvents;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Generic Agent Client Protocol (ACP) v1 chat client for Kompile CLI chat.
 *
 * <p>Drives any external ACP-compatible coding agent over stdio JSON-RPC 2.0 via
 * {@link AcpClientSession}, exposes workspace-contained {@code fs/*} and {@code terminal/*}
 * handlers when enabled, streams {@link AcpEvent}s as Kompile {@link PassthroughStreamParser}
 * events, and surfaces live session capabilities (modes, config options, slash commands,
 * session listing/resumption).
 */
public final class AcpCliClient implements AutoCloseable {

    public static final class TurnNotStartedException extends Exception {
        public TurnNotStartedException(String message) { super(message); }
        public TurnNotStartedException(String message, Throwable cause) { super(message, cause); }
    }

    public static final class TurnFailedException extends Exception {
        public TurnFailedException(String message) { super(message); }
        public TurnFailedException(String message, Throwable cause) { super(message, cause); }
    }

    private final Path workingDirectory;
    private final AcpClientSession session = new AcpClientSession();
    private final AcpClientHandlers.LocalHandlers localHandlers;

    private volatile String command;
    private volatile List<String> args = List.of();
    private volatile Map<String, String> extraEnv = Map.of();
    private volatile List<AcpProtocol.McpServerConfig> mcpServers = List.of();
    private volatile boolean mcpServersExplicit = false;
    private volatile List<AcpProtocol.McpServerConfig> additionalMcpServers = List.of();
    private volatile boolean exposeClientFs = true;
    private volatile boolean exposeClientTerminal = true;
    private volatile boolean skipPermissions = true;
    private volatile AcpClientHandlers.PermissionHandler customPermissionHandler;
    private volatile String nativeSessionId;
    private volatile BooleanSupplier cancellationCheck = () -> false;
    private volatile Consumer<AcpSessionUpdate> updateListener;

    public AcpCliClient(Path workingDirectory) {
        this.workingDirectory = (workingDirectory == null ? Path.of(".") : workingDirectory)
                .toAbsolutePath().normalize();
        this.localHandlers = new AcpClientHandlers.LocalHandlers(this.workingDirectory, List.of());
    }

    public void configure(ChatConfig config) {
        if (config == null) return;
        String configuredCmd = config.getAcpCommand();
        List<String> configuredArgs = config.getAcpArgs();
        if ((configuredCmd == null || configuredCmd.isBlank()) && config.getAcpPreset() != null) {
            AcpAgentPresets.Preset preset = AcpAgentPresets.find(config.getAcpPreset());
            if (preset != null) {
                configuredCmd = preset.command();
                if (configuredArgs == null || configuredArgs.isEmpty()) {
                    configuredArgs = preset.args();
                }
            }
        }
        if (configuredCmd != null && !configuredCmd.isBlank()) {
            List<String> split = AcpAgentPresets.splitCommand(configuredCmd);
            if (!split.isEmpty()) {
                this.command = split.get(0);
                List<String> merged = new ArrayList<>();
                if (split.size() > 1) {
                    merged.addAll(split.subList(1, split.size()));
                }
                if (configuredArgs != null) {
                    merged.addAll(configuredArgs);
                }
                this.args = List.copyOf(merged);
            }
        }
        if (config.getAcpEnv() != null) {
            this.extraEnv = Map.copyOf(config.getAcpEnv());
        }
        this.exposeClientFs = config.isAcpExposeClientFs();
        this.exposeClientTerminal = config.isAcpExposeClientTerminal();
    }

    public void setCommand(String command, List<String> args) {
        this.command = Objects.requireNonNull(command, "command");
        this.args = args == null ? List.of() : List.copyOf(args);
    }

    public void setEnvironment(Map<String, String> env) {
        this.extraEnv = env == null ? Map.of() : Map.copyOf(env);
    }

    public void setMcpServers(List<AcpProtocol.McpServerConfig> mcpServers) {
        this.mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
        this.mcpServersExplicit = true;
    }

    public void setAdditionalMcpServers(List<AcpProtocol.McpServerConfig> additionalMcpServers) {
        this.additionalMcpServers = additionalMcpServers == null ? List.of() : List.copyOf(additionalMcpServers);
    }

    public void setExposeClientFs(boolean expose) {
        this.exposeClientFs = expose;
    }

    public void setExposeClientTerminal(boolean expose) {
        this.exposeClientTerminal = expose;
    }

    public void setSkipPermissions(boolean skipPermissions) {
        this.skipPermissions = skipPermissions;
    }

    public void setPermissionHandler(AcpClientHandlers.PermissionHandler handler) {
        this.customPermissionHandler = handler;
    }

    public void setCancellationCheck(BooleanSupplier cancellationCheck) {
        this.cancellationCheck = cancellationCheck == null ? () -> false : cancellationCheck;
    }

    public void setUpdateListener(Consumer<AcpSessionUpdate> updateListener) {
        this.updateListener = updateListener;
        session.setUpdateListener(updateListener);
    }

    public void setNativeSessionId(String nativeSessionId) {
        this.nativeSessionId = (nativeSessionId == null || nativeSessionId.isBlank()) ? null : nativeSessionId.trim();
    }

    public String nativeSessionId() {
        return nativeSessionId != null ? nativeSessionId : session.sessionId();
    }

    public boolean isRunning() {
        return session.isRunning();
    }

    public AcpProtocol.ImplementationInfo agentInfo() { return session.agentInfo(); }
    public AcpProtocol.AgentCapabilities agentCapabilities() { return session.agentCapabilities(); }
    public List<AcpProtocol.SessionMode> availableModes() { return session.availableModes(); }
    public String currentModeId() { return session.currentModeId(); }
    public List<AcpProtocol.ConfigOption> configOptions() { return session.configOptions(); }
    public List<AcpProtocol.AvailableCommand> availableCommands() { return session.availableCommands(); }

    public void ensureConnected() throws TurnNotStartedException {
        if (command == null || command.isBlank()) {
            throw new TurnNotStartedException(
                    "No ACP agent command configured; set --acp-command or run `/acp connect <command> [args...]`.");
        }
        try {
            String sid = session.open(buildLaunch(), nativeSessionId);
            this.nativeSessionId = sid;
        } catch (AcpClientSession.NotStartedException e) {
            throw new TurnNotStartedException(e.getMessage(), e);
        }
    }

    public String send(String model, String prompt, List<AcpContent> attachments,
                       Consumer<PassthroughStreamParser.PassthroughEvent> onEvent)
            throws TurnNotStartedException, TurnFailedException {
        return send(model, prompt, attachments, onEvent, null);
    }

    public String send(String model, String prompt, List<AcpContent> attachments,
                       Consumer<PassthroughStreamParser.PassthroughEvent> onEvent,
                       Consumer<AcpSessionUpdate> onSessionUpdate)
            throws TurnNotStartedException, TurnFailedException {
        ensureConnected();
        if (model != null && !model.isBlank()) {
            try {
                boolean hasModelOpt = session.configOptions().stream()
                        .anyMatch(opt -> "model".equals(opt.id()) || "model".equals(opt.category()));
                if (hasModelOpt) {
                    session.setConfigOption("model", model);
                }
            } catch (Exception ignored) {
                // Target ACP agent may ignore or manage its own model selection.
            }
        }
        Consumer<AcpSessionUpdate> installed = updateListener;
        Consumer<AcpSessionUpdate> combinedUpdates = onSessionUpdate == null ? installed
                : installed == null ? onSessionUpdate : update -> {
                    installed.accept(update);
                    onSessionUpdate.accept(update);
                };
        try {
            AcpClientSession.TurnResult result = session.prompt(
                    prompt,
                    attachments,
                    AgyAcpEvents.forwardingTo(onEvent),
                    combinedUpdates,
                    cancellationCheck,
                    0L);
            if (result.sessionId() != null && !result.sessionId().isBlank()) {
                this.nativeSessionId = result.sessionId();
            }
            return result.text();
        } catch (AcpClientSession.TurnFailedException e) {
            throw new TurnFailedException(e.getMessage(), e);
        }
    }

    public void setMode(String modeId) throws IOException, InterruptedException, TimeoutException, TurnNotStartedException {
        ensureConnected();
        session.setMode(modeId);
    }

    public List<AcpProtocol.ConfigOption> setConfigOption(String configId, String value)
            throws IOException, InterruptedException, TimeoutException, TurnNotStartedException {
        ensureConnected();
        return session.setConfigOption(configId, value);
    }

    public AcpClientSession.SessionListPage listSessions()
            throws IOException, InterruptedException, TimeoutException, TurnNotStartedException {
        ensureConnected();
        return session.listSessions(workingDirectory, null);
    }

    public void resetSession() {
        nativeSessionId = null;
        session.forgetSession();
    }

    @Override
    public void close() {
        session.close();
        localHandlers.close();
        nativeSessionId = null;
    }

    private AcpClientSession.Launch buildLaunch() {
        Map<String, String> env = new LinkedHashMap<>(extraEnv);
        AcpClientHandlers.PermissionHandler permHandler = customPermissionHandler != null
                ? customPermissionHandler
                : AcpClientHandlers.policyPermissionHandler(skipPermissions);
        AcpProtocol.ClientCapabilities caps = new AcpProtocol.ClientCapabilities(
                exposeClientFs, exposeClientFs, exposeClientTerminal);
        // Avoid injecting kompile mcp-stdio into kompile acp itself (which already has native Kompile tools),
        // while still forwarding any explicit session-scoped external MCP servers (e.g. from ACP session/new).
        List<AcpProtocol.McpServerConfig> resolvedMcps = mcpServersExplicit
                ? mcpServers
                : defaultKompileMcpServers(workingDirectory);
        List<AcpProtocol.McpServerConfig> baseMcps = isSelfKompileAcp() ? List.of() : resolvedMcps;
        List<AcpProtocol.McpServerConfig> effectiveMcps = mergeMcpServers(baseMcps, additionalMcpServers);
        return new AcpClientSession.Launch(
                command,
                args,
                workingDirectory,
                env,
                effectiveMcps,
                caps,
                new AcpProtocol.ImplementationInfo("kompile", "Kompile CLI", "1.0.0"),
                permHandler,
                exposeClientFs ? localHandlers : null,
                exposeClientTerminal ? localHandlers : null,
                null);
    }

    /** Merges base MCP servers with additional session-scoped MCP servers (preserving order, deduping by name). */
    static List<AcpProtocol.McpServerConfig> mergeMcpServers(
            List<AcpProtocol.McpServerConfig> base,
            List<AcpProtocol.McpServerConfig> extras) {
        if ((base == null || base.isEmpty()) && (extras == null || extras.isEmpty())) {
            return List.of();
        }
        Map<String, AcpProtocol.McpServerConfig> merged = new LinkedHashMap<>();
        if (base != null) {
            for (AcpProtocol.McpServerConfig s : base) {
                if (s != null && s.name() != null && !s.name().isBlank()) {
                    merged.put(s.name().trim(), s);
                }
            }
        }
        if (extras != null) {
            for (AcpProtocol.McpServerConfig s : extras) {
                if (s != null && s.name() != null && !s.name().isBlank()) {
                    merged.put(s.name().trim(), s);
                }
            }
        }
        return List.copyOf(merged.values());
    }

    /** Optional Streamable HTTP MCP URL (e.g. {@code http://127.0.0.1:8787/mcp}) passed via ACP {@code session/new}. */
    public static final String ACP_MCP_URL_ENV = "KOMPILE_ACP_MCP_URL";
    public static final String ACP_MCP_URL_PROP = "kompile.acp.mcpUrl";
    /** Optional Bearer token sent with {@link #ACP_MCP_URL_ENV}. */
    public static final String ACP_MCP_TOKEN_ENV = "KOMPILE_ACP_MCP_TOKEN";
    public static final String ACP_MCP_TOKEN_PROP = "kompile.acp.mcpToken";
    /** Set to {@code true} to skip attaching Kompile's MCP memory server to external ACP sessions. */
    public static final String ACP_MCP_DISABLE_ENV = "KOMPILE_ACP_MCP_DISABLE";
    public static final String ACP_MCP_DISABLE_PROP = "kompile.acp.mcpDisable";

    /**
     * Builds the default Kompile MCP server entry attached to external ACP {@code session/new}
     * requests (such as {@code hermes acp}, {@code opencode acp}, or {@code claude-code-acp}).
     *
     * <p>When {@code KOMPILE_ACP_MCP_URL} (or {@code -Dkompile.acp.mcpUrl}) is set, attaches that
     * standard HTTP/SSE MCP endpoint (for example {@code kompile serve --port 8787}). Otherwise
     * launches {@code kompile mcp-stdio --work-dir <dir> --schema-level=compact} over stdio.</p>
     */
    public static List<AcpProtocol.McpServerConfig> defaultKompileMcpServers(Path workingDirectory) {
        String disabled = envOrProp(ACP_MCP_DISABLE_PROP, ACP_MCP_DISABLE_ENV);
        if ("true".equalsIgnoreCase(disabled) || "1".equals(disabled)) {
            return List.of();
        }
        String httpUrl = envOrProp(ACP_MCP_URL_PROP, ACP_MCP_URL_ENV);
        if (httpUrl != null && !httpUrl.isBlank()) {
            String token = envOrProp(ACP_MCP_TOKEN_PROP, ACP_MCP_TOKEN_ENV);
            Map<String, String> headers = (token != null && !token.isBlank())
                    ? Map.of("Authorization", "Bearer " + token.trim())
                    : Map.of();
            String trimmed = httpUrl.trim();
            AcpProtocol.McpServerConfig cfg = trimmed.endsWith("/sse")
                    ? AcpProtocol.McpServerConfig.sse("kompile", trimmed, headers)
                    : AcpProtocol.McpServerConfig.http("kompile", trimmed, headers);
            return List.of(cfg);
        }
        Path wd = (workingDirectory == null ? Path.of(".") : workingDirectory).toAbsolutePath().normalize();
        List<String> mcpArgs = List.of("mcp-stdio", "--work-dir", wd.toString(), "--schema-level=compact");
        List<String> cmd;
        try {
            cmd = CliProcessLauncher.commandFor(mcpArgs);
        } catch (IOException e) {
            cmd = new ArrayList<>();
            cmd.add("kompile");
            cmd.addAll(mcpArgs);
        }
        if (cmd.isEmpty()) {
            return List.of();
        }
        return List.of(AcpProtocol.McpServerConfig.stdio(
                "kompile", cmd.get(0), cmd.subList(1, cmd.size()), Map.of()));
    }

    private static String envOrProp(String prop, String env) {
        String v = System.getProperty(prop);
        if (v != null && !v.isBlank()) return v.trim();
        v = System.getenv(env);
        return (v != null && !v.isBlank()) ? v.trim() : null;
    }

    private boolean isSelfKompileAcp() {
        if (command == null) return false;
        String base = Path.of(command).getFileName().toString().toLowerCase(Locale.ROOT);
        return (base.equals("kompile") || base.equals("kompile.exe"))
                && args.stream().anyMatch(a -> "acp".equals(a) || "--acp".equals(a));
    }
}
