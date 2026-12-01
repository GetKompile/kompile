package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.workflow.WorkflowModelDefaults;
import ai.kompile.cli.main.chat.workflow.WorkflowSessionContext;
import ai.kompile.cli.main.chat.workflow.WorkflowTeam;

import java.util.ArrayList;
import java.util.List;

/**
 * The saved-conversation, tool and agent listings the terminal prints and web input returns.
 * One rendering, so the two surfaces cannot drift; the caller supplies the renderers (a
 * colourless {@link TerminalRenderer} for web text) and its own trailing hint.
 */
public final class ChatListings {
    private ChatListings() { }

    /** {@code /conversations} and local {@code /sessions}: every saved chat, the current one marked. */
    public static String conversations(List<ChatHistory.ConversationSummary> conversations, String currentSession,
                                       TerminalRenderer renderer, AsciiRenderer ascii) {
        if (conversations.isEmpty()) return "No saved conversations.";
        List<List<String>> rows = new ArrayList<>();
        for (ChatHistory.ConversationSummary c : conversations) {
            String sid = c.sessionId().equals(currentSession) ? renderer.green("● " + c.sessionId()) : c.sessionId();
            String title = c.title().isEmpty() ? renderer.dim("(empty)") : c.title();
            rows.add(List.of(sid, c.started(), c.agent(), title));
        }
        return ascii.sectionHeader("Saved Conversations") + "\n"
                + ascii.table(List.of("Session", "Started", "Agent", "Title"), rows);
    }

    /** {@code /local-tools} and local {@code /tools}: the tools {@code agentName} may call. */
    public static String tools(List<CliTool> tools, String agentName, AsciiRenderer ascii) {
        List<List<String>> rows = new ArrayList<>();
        for (CliTool tool : tools) {
            String desc = tool.description() == null ? "" : tool.description();
            if (desc.length() > 55) desc = desc.substring(0, 52) + "...";
            // A tool that needs no permission (resume) has no key.
            String permission = tool.permissionKey() == null ? "none" : tool.permissionKey();
            rows.add(List.of(tool.id(), permission, desc));
        }
        return ascii.sectionHeader("Local CLI Tools (" + tools.size() + ") — agent: " + agentName) + "\n"
                + ascii.table(List.of("Tool", "Permission", "Description"), rows);
    }

    /**
     * {@code /local-agents} and local {@code /agents}: primary agents (the active one marked) and
     * subagents, then the workflow team the session enforces, when it has one.
     */
    public static String agents(AgentRegistry registry, String activeAgent, WorkflowSessionContext workflow,
                                ChatConfig chatConfig, TerminalRenderer renderer, AsciiRenderer ascii) {
        List<List<String>> agentRows = new ArrayList<>();
        for (AgentConfig a : registry.getPrimaryAgents()) {
            String active = a.getName().equals(activeAgent) ? renderer.green("●") : "";
            agentRows.add(List.of(a.getName(), "primary", a.getDisplayName(), active));
        }
        for (AgentConfig a : registry.getSubagents()) {
            agentRows.add(List.of(a.getName(), renderer.dim("subagent"), a.getDisplayName(), ""));
        }
        StringBuilder text = new StringBuilder(ascii.sectionHeader("Local Agents")).append('\n')
                .append(ascii.table(List.of("Agent", "Type", "Description", "Active"), agentRows));
        // Workflow team: the participants this session actually enforces, with the caller
        // marked — complements the generic agent registry above.
        if (workflow != null) {
            WorkflowTeam team = workflow.snapshot().team();
            String caller = workflow.enforcement().callerParticipant();
            List<List<String>> teamRows = new ArrayList<>();
            for (WorkflowTeam.Participant participant : team.participants().values()) {
                boolean self = participant.id().equals(caller);
                teamRows.add(List.of(
                        self ? participant.id() + " " + renderer.green("(you)") : participant.id(),
                        participant.role(),
                        WorkflowModelDefaults.describe(team, participant, chatConfig),
                        String.join(", ", participant.capabilities()),
                        participant.delegatesTo().isEmpty()
                                ? renderer.dim("—") : String.join(", ", participant.delegatesTo())));
            }
            text.append("\n\n").append(ascii.sectionHeader("Workflow Team: " + team.name())).append('\n')
                    .append(ascii.table(List.of("Participant", "Role", "Model", "Capabilities", "Delegates To"), teamRows));
        }
        return text.toString();
    }
}
