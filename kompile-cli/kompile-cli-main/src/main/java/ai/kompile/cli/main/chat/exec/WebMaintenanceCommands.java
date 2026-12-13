package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ChatMemory;
import ai.kompile.cli.main.chat.config.AutoCompactSettings;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.MemoryCompactor;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Session maintenance commands over web input: {@code /title}, {@code /memory},
 * {@code /auto-compact}, {@code /mcp} and {@code /agent}, from the same owners the terminal
 * uses. Commands bound to the terminal or to a running terminal conversation get
 * {@link #alternative}: what they do there and what does it on web.
 */
final class WebMaintenanceCommands {
    private WebMaintenanceCommands() { }

    private static final TerminalRenderer PLAIN = new TerminalRenderer(false);

    /** {@code /title [text]}: shows or sets the transcript's title, as the terminal does. */
    static WebCommandResolver.Resolution title(String arguments, String sessionId) {
        if (!BackgroundProcessManager.isSafeSessionId(sessionId)) {
            return invalid("/title", "/title needs this chat's session; nothing was changed.");
        }
        String requested = arguments == null ? "" : arguments.strip();
        ChatHistory history = new ChatHistory(sessionId);
        try {
            ObjectNode data = JsonUtils.standardMapper().createObjectNode();
            if (requested.isEmpty()) {
                String current = history.readSessionTitle();
                if (current == null) return ok("/title", "Session title: none yet; the first message names this chat.", null);
                data.put("title", current);
                return ok("/title", "Session title: " + current, data);
            }
            String updated = history.renameSession(requested);
            if (updated == null || updated.isBlank()) return invalid("/title", "That title is empty once cleaned up; nothing was changed.");
            // renamed marks an explicit rename, which the page applies like a rename typed in its chat list.
            data.put("title", updated).put("renamed", true);
            return ok("/title", "Session title updated: " + updated, data);
        } catch (RuntimeException failed) {
            return invalid("/title", "Could not save the session title: " + failed.getMessage());
        } finally {
            history.close();
        }
    }

    static final String MEMORY_USAGE = """
            Usage: /memory                         memory status
                   /memory show                    loaded MEMORY.md content
                   /memory search <query>          search every memory source
                   /memory compact [global] [apply] collapse duplicate memories (dry run unless apply)""";

    private static final Set<String> MEMORY_TOGGLES = Set.of("on", "off", "persistent on", "persistent off",
            "transcripts on", "transcripts off", "rag on", "rag off");

    /** {@code /memory}: status, MEMORY.md content, search and compaction; the toggles stay terminal-side. */
    static WebCommandResolver.Resolution memory(String arguments, String sessionId, Path directory, boolean manage) {
        if (directory == null) return invalid("/memory", "/memory needs this chat's workspace; nothing was read.");
        String rest = arguments == null ? "" : arguments.strip();
        String lower = rest.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        ChatMemory memory = new ChatMemory(null, sessionId, true, directory);
        if (lower.isEmpty()) return ok("/memory", memory.getStatus(), null);
        if (lower.equals("show")) {
            String content = memory.getPersistentMemoryContent();
            return ok("/memory", content != null && !content.isBlank() ? content
                    : "No MEMORY.md files found. Create one at .kompile/memory/MEMORY.md (project) "
                    + "or ~/.kompile/memory/MEMORY.md (global).", null);
        }
        if (lower.equals("reload")) {
            return ok("/memory", "Web runs read MEMORY.md fresh at the start of each run; there is nothing to reload.", null);
        }
        if (lower.equals("search") || lower.startsWith("search ")) {
            String query = rest.substring("search".length()).strip();
            if (query.isEmpty()) return invalid("/memory", "Usage: /memory search <query>");
            return ok("/memory", memory.search(query), null);
        }
        if (lower.equals("compact") || lower.startsWith("compact ")) {
            Set<String> words = Set.copyOf(Arrays.asList(lower.split(" ")));
            String scope = words.contains("global") ? "global" : "project";
            boolean apply = words.contains("apply") || words.contains("--apply");
            if (apply && !manage) {
                return invalid("/memory", "Applying memory compaction needs management permission in this chat; "
                        + "/memory compact without apply shows the plan. Nothing was changed.");
            }
            try {
                Path memoryDir = MemoryTool.memoryDirectory(scope, directory);
                MemoryCompactor.Plan plan = apply ? MemoryCompactor.apply(memoryDir) : MemoryCompactor.plan(memoryDir);
                return ok("/memory", plan.render(apply), null);
            } catch (IOException | RuntimeException failed) {
                return invalid("/memory", "Memory compaction failed: " + failed.getMessage());
            }
        }
        if (MEMORY_TOGGLES.contains(lower)) {
            return invalid("/memory", "/memory " + lower + " switches a memory source for one running terminal "
                    + "session. Web runs load memory as the chat harness is configured; nothing was changed.");
        }
        return invalid("/memory", MEMORY_USAGE);
    }

    /**
     * {@code /auto-compact}: shows the compaction settings later runs use and, with management
     * permission, changes them in the config file they came from, as the terminal does.
     */
    static WebCommandResolver.Resolution autoCompact(String arguments, ChatConfig shown, Supplier<ChatConfig> saved,
                                                     boolean manage) {
        if (shown == null) return invalid("/auto-compact", "/auto-compact needs this chat's workspace; nothing was changed.");
        ChatConfig config = shown;
        boolean changed = false;
        if (!AutoCompactSettings.isStatus(arguments)) {
            if (!manage) {
                return invalid("/auto-compact", "Changing auto-compaction needs management permission in this chat; "
                        + "bare /auto-compact shows the settings. Nothing was changed.");
            }
            try {
                // The grammar is checked first, so a typo gets the usage whatever the config.
                if (!AutoCompactSettings.apply(shown.copy(), arguments)) return invalid("/auto-compact", AutoCompactSettings.USAGE);
                ChatConfig target = saved.get();
                if (target == null) {
                    return invalid("/auto-compact", "This chat's route comes from the environment, so there is no saved "
                            + "chat configuration to change. Save one with kompile chat --setup. Nothing was changed.");
                }
                AutoCompactSettings.apply(target, arguments);
                target.saveLoadedOrGlobal();
                config = target;
                changed = true;
            } catch (IllegalArgumentException | IllegalStateException | IOException failed) {
                return invalid("/auto-compact", "Could not update auto-compaction: " + failed.getMessage()
                        + "\n" + AutoCompactSettings.USAGE);
            }
        }
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Auto-compaction", config.isAutoCompactEnabled() ? "enabled" : "disabled");
        rows.put("Threshold", String.format(Locale.ROOT, "%.0f%% of the context window", config.getAutoCompactThreshold() * 100.0d));
        rows.put("Context window", AutoCompactSettings.tokens(config.getContextWindowTokens()));
        rows.put("Max output", AutoCompactSettings.tokens(config.getMaxOutputTokens()));
        rows.put("Reserve", AutoCompactSettings.tokens(config.getCompactionReserveTokens()));
        rows.put("Local mode", config.getLocalCompactionMode());
        AsciiRenderer ascii = new AsciiRenderer(PLAIN, 120);
        String panel = ascii.panel(changed ? "Auto-compaction updated" : "Auto-compaction", ascii.keyValueList(rows));
        return ok("/auto-compact", panel + "\nThe next run applies these to its model's limits (auto = the model's own). "
                + "Routes that compact on their own side, such as Claude Code, ignore them.", null);
    }

    /** {@code /local-runtime}: shows or updates local model prefill/KV/chunk sizing overrides. */
    static WebCommandResolver.Resolution localRuntime(String arguments, ChatConfig shown, boolean manage) {
        Path home = ai.kompile.cli.common.KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        ai.kompile.cli.main.models.LocalRuntimeSettings.Outcome outcome =
                ai.kompile.cli.main.models.LocalRuntimeSettings.execute(home, shown, arguments, manage);
        return outcome.ok()
                ? ok("/local-runtime", outcome.message(), null)
                : invalid("/local-runtime", outcome.message());
    }

    /** {@code /mcp}: the configured servers; reconnecting a running route's servers stays terminal-side. */
    static WebCommandResolver.Resolution mcp(String arguments, Path directory) {
        String rest = arguments == null ? "" : arguments.strip().toLowerCase(Locale.ROOT);
        if (directory == null) return invalid("/mcp", "/mcp needs this chat's workspace; nothing was read.");
        if (rest.isEmpty() || rest.equals("status") || rest.equals("list")) {
            return ok("/mcp", WebSessionReports.mcpServers(directory)
                    + "\nEach run starts its servers fresh; /tools lists the tools this chat's agent gets.", null);
        }
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.LIVE_SESSION_REQUIRED, "/mcp",
                "/mcp " + rest + " acts on the servers of a running Claude Code route in the terminal. Web runs "
                        + "start their servers fresh each run; nothing was changed.", null);
    }

    /** {@code /agent} and {@code /local-agent}: the agent this chat's runs act as; switching is the agent menu's. */
    static WebCommandResolver.Resolution agent(String command, String arguments, String current) {
        if (arguments != null && !arguments.isBlank()) {
            return invalid(command, "This chat's agent is chosen in the agent menu, and /role <name> switches its role. "
                    + "Nothing was changed.");
        }
        return ok(command, "Agent: " + (current == null ? "unknown" : current)
                + "\nChoose another in the agent menu, or /role <name> to switch this chat's role.", null);
    }

    /**
     * What a terminal-bound or live-conversation command does there and what does it on web; null
     * for commands without one.
     */
    static String alternative(String name) {
        return switch (name) {
            case "restart", "reset" -> "/" + name + " restarts the terminal's chat process. Here, start a new chat, or "
                    + "/clear to begin a fresh conversation (the old one stays resumable). Nothing was done.";
            case "reset-all" -> "/reset-all relaunches every terminal chat session; web chats have no counterpart. "
                    + "Nothing was done.";
            case "passthrough" -> "/passthrough hands the terminal to a native agent. Here, choose Claude Code, Codex "
                    + "or another native agent in the agent menu. Nothing was done.";
            case "resume", "resume-all" -> "/" + name + " reopens past chats in the terminal. Here, open one from the "
                    + "chat list; /sessions lists them. Nothing was done.";
            case "forward" -> "/forward runs a command in another agent's CLI in the terminal. Here, choose that agent "
                    + "in the agent menu and send the command to it. Nothing was done.";
            case "image", "file", "attach", "attachments" -> "/" + name + " manages the terminal's pending attachments. "
                    + "Here, attach files with the attach button; they go with your next message. Nothing was done.";
            case "compact" -> "/compact compacts a running terminal conversation in memory. Web runs rebuild their "
                    + "context from the transcript and follow the auto-compaction settings (/auto-compact). "
                    + "Nothing was changed.";
            case "auto-dequeue" -> "/auto-dequeue toggles a running terminal session's queue flag. /queue-status shows "
                    + "this chat's queue. Nothing was changed.";
            case "direction" -> "/direction steers a running terminal session's direction judge. /judge shows this "
                    + "chat's judge settings. Nothing was changed.";
            case "deflection" -> "/deflection reports a running terminal session's deflection monitor, which the "
                    + "project's enforcer config enables (deflectionDetection). /judge shows this chat's judge "
                    + "settings. Nothing was changed.";
            case "rag" -> "/rag switches RAG for server-mode chats; web chats run locally, where the terminal refuses "
                    + "it too. /memory shows this chat's memory sources. Nothing was changed.";
            default -> null;
        };
    }

    private static WebCommandResolver.Resolution ok(String command, String text, ObjectNode data) {
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.COMPLETED, command, text, null, data);
    }

    private static WebCommandResolver.Resolution invalid(String command, String text) {
        return new WebCommandResolver.Resolution(WebCommandResolver.Status.INVALID, command, text, null);
    }
}
