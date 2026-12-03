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
package ai.kompile.cli.main.chat.acp;

import ai.kompile.cli.common.agent.acp.AcpClientSession;
import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.main.chat.config.AcpAgentPresets;
import ai.kompile.cli.main.chat.config.AcpChatProvider;
import ai.kompile.cli.main.chat.config.AcpCliClient;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;

import java.io.PrintStream;
import java.util.List;
import java.util.Locale;

/**
 * Interactive {@code /acp} slash command handler for Kompile CLI chat.
 * Lets users inspect, connect to, and control external ACP v1 coding agents directly
 * from the chat REPL.
 */
public final class AcpSlashCommand {

    private AcpSlashCommand() {}

    public static void handle(String rawArgs, ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        String trimmed = rawArgs == null ? "" : rawArgs.trim();
        if (trimmed.isEmpty() || "help".equalsIgnoreCase(trimmed)) {
            printUsage(out);
            return;
        }
        String[] parts = trimmed.split("\\s+", 2);
        String sub = parts[0].toLowerCase(Locale.ROOT);
        String rest = parts.length > 1 ? parts[1].trim() : "";

        switch (sub) {
            case "status" -> handleStatus(config, directClient, out);
            case "presets" -> handlePresets(out);
            case "connect" -> handleConnect(rest, config, directClient, out);
            case "mode" -> handleMode(rest, config, directClient, out);
            case "config" -> handleConfig(rest, config, directClient, out);
            case "sessions" -> handleSessions(config, directClient, out);
            case "disconnect", "reset" -> handleDisconnect(directClient, out);
            default -> {
                out.println("Unknown /acp subcommand: " + sub);
                printUsage(out);
            }
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("Agent Client Protocol (ACP) v1 commands:");
        out.println("  /acp status                     Show current ACP connection, agent capabilities, mode, and config");
        out.println("  /acp presets                    List built-in ACP agent presets");
        out.println("  /acp connect <preset|cmd ...>   Connect this chat to an external ACP agent");
        out.println("  /acp mode [modeId]              List or switch ACP session modes");
        out.println("  /acp config [id value]          List or set ACP session config options");
        out.println("  /acp sessions                   List sessions advertised by the connected ACP agent");
        out.println("  /acp disconnect                 Close the current ACP agent subprocess");
        out.println("  (Tip: run `kompile acp` or `kompile chat --acp` to expose Kompile itself as an ACP server.)");
    }

    private static void handleStatus(ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        if (config == null || !config.isAcpNative()) {
            out.println("ACP client mode is not active (current provider: "
                    + (config == null ? "none" : config.getProvider()) + ").");
            out.println("Use `/acp connect <preset|command>` or launch with `kompile chat --provider acp --acp-command \"...\"`.");
            return;
        }
        out.println("ACP provider active:");
        out.println("  Command:  " + (config.getAcpCommand() != null ? config.getAcpCommand() : "(preset " + config.getAcpPreset() + ")"));
        if (config.getAcpArgs() != null && !config.getAcpArgs().isEmpty()) {
            out.println("  Args:     " + String.join(" ", config.getAcpArgs()));
        }
        out.println("  Client FS:       " + config.isAcpExposeClientFs());
        out.println("  Client Terminal: " + config.isAcpExposeClientTerminal());
        if (directClient == null) return;
        AcpCliClient acp = directClient.getAcpClient();
        if (acp != null && acp.isRunning()) {
            AcpProtocol.ImplementationInfo info = acp.agentInfo();
            AcpProtocol.AgentCapabilities caps = acp.agentCapabilities();
            out.println("  Connected:       " + info.title() + " (" + info.name() + " " + info.version() + ")");
            out.println("  Session ID:      " + acp.nativeSessionId());
            if (acp.currentModeId() != null) {
                out.println("  Current mode:    " + acp.currentModeId());
            }
            out.println("  Capabilities:    load=" + caps.loadSession()
                    + ", list=" + caps.listSessions()
                    + ", resume=" + caps.resumeSession()
                    + ", image=" + caps.promptImage()
                    + ", embeddedContext=" + caps.promptEmbeddedContext());
        } else {
            out.println("  Connection:      not yet started (will connect on next message or `/acp connect`)");
        }
    }

    private static void handlePresets(PrintStream out) {
        out.println("Built-in ACP agent presets:");
        for (AcpAgentPresets.Preset preset : AcpAgentPresets.all()) {
            String cmd = preset.args().isEmpty()
                    ? preset.command()
                    : preset.command() + " " + String.join(" ", preset.args());
            out.printf("  %-12s %-28s %s%n", preset.id(), cmd, preset.description());
        }
    }

    private static void handleConnect(String rest, ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        if (config == null || directClient == null) {
            out.println("Cannot switch to ACP client mode without an active local chat session.");
            return;
        }
        if (rest.isBlank()) {
            out.println("Usage: /acp connect <preset|command [args...]>");
            return;
        }
        AcpAgentPresets.Preset preset = AcpAgentPresets.find(rest);
        String cmd;
        List<String> args;
        if (preset != null) {
            cmd = preset.command();
            args = preset.args();
            config.setAcpPreset(preset.id());
            config.setAcpCommand(cmd);
            config.setAcpArgs(args);
        } else {
            List<String> tokens = AcpAgentPresets.splitCommand(rest);
            if (tokens.isEmpty()) {
                out.println("Usage: /acp connect <preset|command [args...]>");
                return;
            }
            cmd = tokens.get(0);
            args = tokens.size() > 1 ? tokens.subList(1, tokens.size()) : List.of();
            config.setAcpPreset(null);
            config.setAcpCommand(cmd);
            config.setAcpArgs(args);
        }
        config.setProvider(AcpChatProvider.ID);
        config.setChatMode("standard");
        directClient.resetAcpClient();
        try {
            AcpCliClient acp = directClient.getAcpClient();
            acp.ensureConnected();
            AcpProtocol.ImplementationInfo info = acp.agentInfo();
            out.println("Connected to ACP agent: " + info.title()
                    + (info.version().isBlank() ? "" : " " + info.version())
                    + " (session " + acp.nativeSessionId() + ")");
        } catch (Exception e) {
            out.println("Failed to connect to ACP agent '" + cmd + "': " + e.getMessage());
        }
    }

    private static void handleMode(String rest, ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        AcpCliClient acp = requireActiveAcp(config, directClient, out);
        if (acp == null) return;
        try {
            if (rest.isBlank()) {
                acp.ensureConnected();
                out.println("Current ACP mode: " + acp.currentModeId());
                for (AcpProtocol.SessionMode m : acp.availableModes()) {
                    String marker = m.id().equals(acp.currentModeId()) ? "*" : " ";
                    out.println("  " + marker + " " + m.id() + " — " + m.name()
                            + (m.description() == null ? "" : ": " + m.description()));
                }
            } else {
                acp.setMode(rest);
                out.println("Switched ACP mode to: " + acp.currentModeId());
            }
        } catch (Exception e) {
            out.println("ACP mode command failed: " + e.getMessage());
        }
    }

    private static void handleConfig(String rest, ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        AcpCliClient acp = requireActiveAcp(config, directClient, out);
        if (acp == null) return;
        try {
            acp.ensureConnected();
            if (rest.isBlank()) {
                List<AcpProtocol.ConfigOption> opts = acp.configOptions();
                if (opts.isEmpty()) {
                    out.println("Connected ACP agent advertises no session config options.");
                    return;
                }
                for (AcpProtocol.ConfigOption opt : opts) {
                    out.println("  " + opt.id() + " = " + opt.currentValue() + " (" + opt.name() + ")");
                    for (AcpProtocol.ConfigOptionValue v : opt.options()) {
                        out.println("      - " + v.value() + (v.name().equals(v.value()) ? "" : " (" + v.name() + ")"));
                    }
                }
            } else {
                String[] kv = rest.split("\\s+", 2);
                if (kv.length < 2) {
                    out.println("Usage: /acp config <configId> <value>");
                    return;
                }
                acp.setConfigOption(kv[0], kv[1]);
                out.println("Updated ACP config `" + kv[0] + "` to `" + kv[1] + "`.");
            }
        } catch (Exception e) {
            out.println("ACP config command failed: " + e.getMessage());
        }
    }

    private static void handleSessions(ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        AcpCliClient acp = requireActiveAcp(config, directClient, out);
        if (acp == null) return;
        try {
            AcpClientSession.SessionListPage page = acp.listSessions();
            if (page.sessions().isEmpty()) {
                out.println("No sessions returned by the ACP agent.");
                return;
            }
            out.println("ACP agent sessions:");
            for (AcpProtocol.SessionInfo info : page.sessions()) {
                out.println("  " + info.sessionId()
                        + (info.title() == null || info.title().isBlank() ? "" : " — " + info.title())
                        + (info.updatedAt() == null ? "" : " [" + info.updatedAt() + "]"));
            }
        } catch (Exception e) {
            out.println("ACP session/list failed: " + e.getMessage());
        }
    }

    private static void handleDisconnect(DirectLlmClient directClient, PrintStream out) {
        if (directClient != null) {
            directClient.resetAcpClient();
        }
        out.println("Disconnected ACP agent subprocess.");
    }

    private static AcpCliClient requireActiveAcp(ChatConfig config, DirectLlmClient directClient, PrintStream out) {
        if (config == null || !config.isAcpNative() || directClient == null) {
            out.println("Not connected to an ACP agent. Run `/acp connect <preset|command>` first.");
            return null;
        }
        return directClient.getAcpClient();
    }
}
