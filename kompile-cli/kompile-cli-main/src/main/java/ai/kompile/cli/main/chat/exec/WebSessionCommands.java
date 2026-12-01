package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.agent.AgentRunController;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.crawl.CrawlRunStore;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.AsciiRenderer;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ResourcePolicy;
import ai.kompile.cli.main.chat.tools.ResourceWizard;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Browser adapters for the terminal's configuration and control commands: {@code /resources},
 * {@code /config}, {@code /provider}, direct tool calls ({@code /tool}, {@code /local-tool}) and
 * crawl-run controls ({@code /crawl}). Each acts through the owner the terminal command uses.
 */
public final class WebSessionCommands {
    private WebSessionCommands() { }

    private static final ObjectMapper JSON = JsonUtils.standardMapper();
    private static final TerminalRenderer PLAIN = new TerminalRenderer(false);
    static final String TOOL_USAGE = "Usage: /tool <tool_name> [json_arguments]\n"
            + "Example: /tool read {\"file_path\":\"pom.xml\"}\n"
            + "Example: /tool glob {\"pattern\":\"**/*.java\"}";
    static final String CRAWL_USAGE = "/crawl [status [run]] | events <run> [n] | pause|resume|step|approve|stop [run]\n"
            + "Controls go to a running kompile crawl session; with one active run the run id may be omitted.";
    /** How long a crawl control waits to see the run apply it before reporting it as requested. */
    static long crawlApplyWaitMillis = 3000;

    private static AsciiRenderer ascii() { return new AsciiRenderer(PLAIN, 120); }

    // ── /resources ──────────────────────────────────────────────────────────

    private static final Set<String> RESOURCE_CHANGES = Set.of("set", "rule", "add", "inherit");

    /**
     * {@code /resources ...}: the terminal's resource policy commands. The wizard forms ask
     * questions, so web names the one-line rule form instead; changes need management rights.
     */
    public static WebCommandResolver.Resolution resources(String arguments, Path directory, boolean manage) {
        String args = arguments == null ? "" : arguments.strip();
        if (directory == null) return outcome(false, "/resources", "/resources needs this chat's workspace; nothing was read.");
        if (ResourceWizard.handles(args)) {
            return outcome(false, "/resources", "The resource wizard asks its questions in a terminal. Add a rule in one line:"
                    + " /resources rule <id> low|high <executable> [argument prefix...] (prefix with global for every project).");
        }
        String local = args.equals("global") ? "" : args.startsWith("global ") ? args.substring("global ".length()).strip() : args;
        String[] parts = local.split("\\s+", 2);
        String action = parts[0].toLowerCase(Locale.ROOT);
        String monitorArgs = action.equals("monitor") && parts.length > 1 ? parts[1].strip() : "";
        boolean changes = RESOURCE_CHANGES.contains(action)
                || (action.equals("monitor") && !monitorArgs.isEmpty() && !Set.of("show", "status").contains(monitorArgs));
        if (changes && !manage) {
            return outcome(false, "/resources", "This chat's route cannot change the resource policy; nothing was changed.");
        }
        String text = ResourcePolicy.command(directory, args);
        return outcome(!text.startsWith("Resource policy error:"), "/resources", text);
    }

    // ── /config and /provider ───────────────────────────────────────────────

    /**
     * {@code /config}: this chat's route as the terminal's local {@code /config} shows it. No part of a
     * key leaves the machine; {@code data.menu = session-config} opens Session configuration.
     */
    public static WebCommandResolver.Resolution config(String arguments, ChatConfig config) {
        if (!blank(arguments)) {
            return outcome(false, "/config", "Usage: /config (shows this chat's route; change it in Session configuration)");
        }
        if (config == null) {
            return withSessionConfig(false, "/config", "No chat configuration. Choose a route in Session configuration.");
        }
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Mode", config.getChatMode());
        if ("passthrough".equals(config.getChatMode())) {
            rows.put("Agent", config.getPassthroughAgent());
            rows.put("Style", config.isPassthroughManaged() ? "Kompile managed" : "Direct");
        } else {
            rows.put("Provider", config.getProvider());
            rows.put("Model", config.getModel());
            try { rows.put("Base URL", config.resolveBaseUrl()); } catch (RuntimeException unresolved) { rows.put("Base URL", "unresolved"); }
            rows.put("API key", config.getApiKey() == null || config.getApiKey().isBlank() ? "not set" : "set");
        }
        rows.put("Config file", config.getLoadedFrom() != null ? config.getLoadedFrom().toString() : "(in-memory)");
        return withSessionConfig(true, "/config", ascii().panel("Chat Configuration", ascii().keyValueList(rows))
                + "\n\nChange the route in Session configuration.");
    }

    /** {@code /provider}: the terminal's vendor and model picker is the Session configuration route wizard. */
    public static WebCommandResolver.Resolution provider(String arguments, ChatConfig config) {
        if (!blank(arguments)) return outcome(false, "/provider", "Usage: /provider (opens this chat's route wizard)");
        String current = config == null ? "" : "passthrough".equals(config.getChatMode())
                ? "Current route: " + config.getPassthroughAgent() + " (passthrough).\n"
                : "Current route: " + config.getProvider() + (config.getModel() == null ? "" : " · " + config.getModel()) + ".\n";
        return withSessionConfig(true, "/provider", current + "Choose the vendor, authentication, credential and model in"
                + " Session configuration → Chat route; the change applies to this chat's next message.");
    }

    private static WebCommandResolver.Resolution withSessionConfig(boolean ok, String command, String text) {
        ObjectNode data = JSON.createObjectNode().put("menu", "session-config").put("section", "route");
        return new WebCommandResolver.Resolution(ok ? WebCommandResolver.Status.COMPLETED
                : WebCommandResolver.Status.INVALID, command, text, null, data);
    }

    // ── /tool and /local-tool ───────────────────────────────────────────────

    /**
     * {@code /tool <name> [json]}: one tool call as the agent's own, with the run's approvals. A
     * request has no one to ask, so an ASK decision is refused (the agent can make the call and be
     * approved). The call finishes within the request, so background launches are refused too.
     */
    public static WebCommandResolver.Resolution tool(String command, String arguments, String sessionId, Path directory,
                                                     AgentConfig agent, AgentRegistry agents,
                                                     PermissionService permissions, ChatConfig config) {
        String rest = arguments == null ? "" : arguments.strip();
        if (rest.isEmpty()) return outcome(false, command, TOOL_USAGE);
        if (directory == null || agent == null || !BackgroundProcessManager.isSafeSessionId(sessionId)) {
            return outcome(false, command, command + " needs this chat's session, workspace and agent; nothing was run.");
        }
        String[] parts = rest.split("\\s+", 2);
        String name = parts[0];
        String argsJson = parts.length > 1 ? parts[1].strip() : "{}";
        JsonNode args;
        try {
            args = JSON.readTree(argsJson);
        } catch (JsonProcessingException malformed) {
            return outcome(false, command, "Arguments must be a JSON object: " + malformed.getOriginalMessage());
        }
        if (args == null || !args.isObject()) return outcome(false, command, "Arguments must be a JSON object.");
        // local_code_index indexes in a background job unless told otherwise (background defaults to true).
        if (("bash".equals(name) && args.path("background").asBoolean(false))
                || ("process".equals(name) && "launch".equals(args.path("action").asText()))
                || ("local_code_index".equals(name) && "index".equals(args.path("action").asText())
                    && args.path("background").asBoolean(true))) {
            return outcome(false, command, "A background launch would end with this request. Ask the agent to start it,"
                    + " or use a terminal" + ("local_code_index".equals(name) ? " (or pass \"background\": false to index"
                    + " while this request waits)" : "") + "; nothing was run.");
        }
        try (BackgroundProcessManager processes = new BackgroundProcessManager(sessionId, directory)) {
            ToolRegistry tools = ToolRegistryFactory.create(JSON, "", agents, permissions, PLAIN, processes, config,
                    new RoleManager(directory));
            if (tools.get(name) == null) {
                return outcome(false, command, "Unknown local tool: " + name + "\nAvailable: "
                        + String.join(", ", new TreeSet<>(tools.ids())));
            }
            ToolContext context = new ToolContext(sessionId, agent, permissions, directory, tools);
            ToolResult result = tools.execute(name, args, context);
            return outcome(!result.isError(), command, PLAIN.renderToolCallComplete(name, argsJson, result));
        } catch (ToolExecutionException failed) {
            if (failed.isPermissionDenied()) {
                return outcome(false, command, PLAIN.renderToolCallDenied(name, failed.getMessage())
                        + "\nThis chat's approvals do not allow it without asking. Allow it in Session configuration →"
                        + " Permissions, or ask the agent to make the call and approve it there.");
            }
            return outcome(false, command, "Tool error: " + failed.getMessage());
        } catch (RuntimeException failed) {
            return outcome(false, command, "Error: " + failed.getMessage());
        }
    }

    // ── /crawl ──────────────────────────────────────────────────────────────

    /**
     * One crawl run's ledger, summarized. {@code ownerAlive} is whether the process that last opened
     * it still runs; null for a ledger that does not record its owner.
     */
    record CrawlRun(String id, Path events, AgentRunController.Snapshot checkpoint, String lastEvent, Instant updated,
                    Boolean ownerAlive) {
        boolean active() { return !CrawlRunStore.CLOSING_EVENTS.contains(lastEvent) && !Boolean.FALSE.equals(ownerAlive); }

        /** Why the run takes no controls: it closed, or its process exited without closing it. */
        String ended() {
            return CrawlRunStore.CLOSING_EVENTS.contains(lastEvent) ? "has ended (last event: " + lastEvent + ")"
                    : "is no longer running (its process exited without closing the run)";
        }
    }

    /**
     * {@code /crawl}: the runs {@code kompile crawl} recorded, their events, and the terminal's
     * controls, which go to the run through its control file and take effect at its next poll.
     */
    public static WebCommandResolver.Resolution crawl(String arguments, boolean manage) {
        String args = arguments == null ? "" : arguments.strip();
        String[] parts = args.isEmpty() ? new String[]{"status"} : args.split("\\s+");
        String op = parts[0].toLowerCase(Locale.ROOT);
        List<CrawlRun> runs;
        try {
            runs = crawlRuns();
        } catch (IOException unreadable) {
            return outcome(false, "/crawl", "Crawl runs could not be read: " + unreadable.getMessage());
        }
        switch (op) {
            case "help" -> { return outcome(true, "/crawl", CRAWL_USAGE); }
            case "status" -> {
                if (parts.length > 2) return outcome(false, "/crawl", "Usage: " + CRAWL_USAGE);
                if (parts.length == 2) {
                    CrawlRun run = find(runs, parts[1]);
                    return run == null ? unknownRun(parts[1]) : outcome(true, "/crawl", describe(run));
                }
                if (runs.isEmpty()) {
                    return outcome(true, "/crawl", "No crawl runs. Start one in a terminal with kompile crawl;"
                            + " /crawl then shows and controls it from here.");
                }
                List<List<String>> rows = new ArrayList<>();
                for (CrawlRun run : runs.subList(0, Math.min(10, runs.size()))) {
                    AgentRunController.Snapshot s = run.checkpoint();
                    rows.add(List.of(run.id(), s == null ? "-" : s.state().name(), s == null ? "-" : s.mode().name(),
                            s == null ? "-" : String.valueOf(s.completedSteps()), s == null ? "-" : String.valueOf(s.toolCalls()),
                            run.lastEvent(), run.active() ? "yes" : "no"));
                }
                return outcome(true, "/crawl", ascii().sectionHeader("Crawl runs (" + runs.size() + ")") + "\n"
                        + ascii().table(List.of("Run", "State", "Mode", "Steps", "Tools", "Last event", "Active"), rows)
                        + "\n\n" + CRAWL_USAGE);
            }
            case "events" -> {
                if (parts.length < 2 || parts.length > 3) return outcome(false, "/crawl", "Usage: /crawl events <run> [n]");
                CrawlRun run = find(runs, parts[1]);
                if (run == null) return unknownRun(parts[1]);
                int limit = 50;
                if (parts.length == 3) {
                    try { limit = Integer.parseInt(parts[2]); } catch (NumberFormatException bad) { limit = 0; }
                    if (limit < 1 || limit > 500) return outcome(false, "/crawl", "Usage: /crawl events <run> [n] (n is 1..500)");
                }
                try {
                    List<String> lines = Files.readAllLines(run.events());
                    return outcome(true, "/crawl", String.join("\n", lines.subList(Math.max(0, lines.size() - limit), lines.size())));
                } catch (IOException unreadable) {
                    return outcome(false, "/crawl", "Unable to read crawl events: " + unreadable.getMessage());
                }
            }
            default -> { }
        }
        if (!CrawlRunStore.CONTROLS.contains(op)) {
            return outcome(false, "/crawl", "Unknown /crawl control: " + op + "\n" + CRAWL_USAGE);
        }
        if (parts.length > 2) return outcome(false, "/crawl", "Usage: /crawl " + op + " [run]");
        if (!manage) return outcome(false, "/crawl", "This chat's route cannot control crawl runs; nothing was sent.");
        CrawlRun run;
        if (parts.length == 2) {
            run = find(runs, parts[1]);
            if (run == null) return unknownRun(parts[1]);
        } else {
            List<CrawlRun> active = runs.stream().filter(CrawlRun::active).toList();
            if (active.size() != 1) {
                return outcome(false, "/crawl", (active.isEmpty() ? "No crawl run is active."
                        : "Several crawl runs are active; name one: /crawl " + op + " <run>.") + " Nothing was sent.");
            }
            run = active.get(0);
        }
        if (!run.active()) {
            return outcome(false, "/crawl", "Crawl run " + run.id() + " " + run.ended() + "; nothing was sent.");
        }
        return control(run, op);
    }

    private static WebCommandResolver.Resolution control(CrawlRun run, String op) {
        CrawlRunStore store = new CrawlRunStore(run.id(), JSON);
        String applied = CrawlRunStore.appliedEvent(op);
        Instant requested = Instant.now();
        try {
            if (!store.requestControl(op, "web")) return unknownRun(run.id());
        } catch (IOException | IllegalArgumentException failed) {
            return outcome(false, "/crawl", "The control could not be sent: " + failed.getMessage());
        }
        long deadline = System.currentTimeMillis() + crawlApplyWaitMillis;
        while (System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100);
                CrawlRun now = summarize(run.id(), run.events());
                if (now != null && appliedSince(run.events(), applied, requested)) {
                    AgentRunController.Snapshot s = now.checkpoint();
                    return outcome(true, "/crawl", "Crawl run " + run.id() + ": " + applied
                            + (s == null ? "" : " (state=" + s.state() + " steps=" + s.completedSteps()
                            + " tools=" + s.toolCalls() + " approval=" + s.approvalPending() + ")"));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (IOException unreadable) {
                break;
            }
        }
        return outcome(true, "/crawl", "Requested " + op + " for crawl run " + run.id()
                + "; it applies at the run's next control poll. /crawl events " + run.id() + " shows when it does.");
    }

    private static boolean appliedSince(Path events, String applied, Instant requested) throws IOException {
        List<String> lines = Files.readAllLines(events);
        for (int i = lines.size() - 1; i >= 0; i--) {
            JsonNode node = JSON.readTree(lines.get(i));
            if (node == null) continue;
            Instant at = parseInstant(node.path("timestamp").asText());
            if (at != null && at.isBefore(requested)) return false;
            if (applied.equals(node.path("type").asText()) && "web".equals(node.path("detail").asText())) return true;
        }
        return false;
    }

    /** Every recorded crawl run, most recently updated first. */
    static List<CrawlRun> crawlRuns() throws IOException {
        Path root = CrawlRunStore.root();
        if (!Files.isDirectory(root)) return List.of();
        List<CrawlRun> runs = new ArrayList<>();
        try (Stream<Path> dirs = Files.list(root)) {
            for (Path dir : dirs.toList()) {
                String id = dir.getFileName().toString();
                Path events = dir.resolve("events.jsonl");
                if (!BackgroundProcessManager.isSafeSessionId(id) || !Files.isRegularFile(events)) continue;
                CrawlRun run = summarize(id, events);
                if (run != null) runs.add(run);
            }
        }
        runs.sort(Comparator.comparing(CrawlRun::updated).reversed());
        return runs;
    }

    private static CrawlRun summarize(String id, Path events) throws IOException {
        List<String> lines = Files.readAllLines(events);
        String last = "";
        JsonNode started = null;
        for (int i = lines.size() - 1; i >= 0 && (last.isEmpty() || started == null); i--) {
            try {
                JsonNode node = JSON.readTree(lines.get(i));
                if (node == null) continue;
                String type = node.path("type").asText();
                if (last.isEmpty() && !"checkpoint".equals(type)) last = type;
                if (started == null && "run_started".equals(type)) started = node;
            } catch (IOException corrupt) {
                // A damaged line is skipped, as the run's own resume does.
            }
        }
        return new CrawlRun(id, events, new CrawlRunStore(id, JSON).latestCheckpoint(), last.isEmpty() ? "-" : last,
                Files.getLastModifiedTime(events).toInstant(), ownerAlive(started));
    }

    /** Whether the process a run_started event names still runs; null when the event does not name one. */
    private static Boolean ownerAlive(JsonNode started) {
        if (started == null) return null;
        Instant start = parseInstant(started.path("processStart").asText());
        long pid;
        try {
            pid = Long.parseLong(started.path("pid").asText());
        } catch (NumberFormatException unrecorded) {
            return null;
        }
        return start == null ? null : BackgroundProcessManager.isProcessAlive(pid, start);
    }

    private static CrawlRun find(List<CrawlRun> runs, String id) {
        return runs.stream().filter(run -> run.id().equals(id)).findFirst().orElse(null);
    }

    private static String describe(CrawlRun run) {
        AgentRunController.Snapshot s = run.checkpoint();
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("Run", run.id());
        rows.put("State", s == null ? "unknown" : s.state().name());
        rows.put("Mode", s == null ? "unknown" : s.mode().name());
        rows.put("Completed steps", s == null ? "-" : String.valueOf(s.completedSteps()));
        rows.put("Tool calls", s == null ? "-" : String.valueOf(s.toolCalls()));
        rows.put("Approval pending", s == null ? "-" : String.valueOf(s.approvalPending()));
        rows.put("Last event", run.lastEvent());
        rows.put("Active", run.active() ? "yes" : "no — " + run.ended());
        rows.put("Ledger", run.events().toString());
        return ascii().panel("Crawl run", ascii().keyValueList(rows));
    }

    private static WebCommandResolver.Resolution unknownRun(String id) {
        return outcome(false, "/crawl", "No crawl run '" + id + "'. /crawl lists the recorded runs.");
    }

    private static Instant parseInstant(String text) {
        try { return Instant.parse(text); } catch (RuntimeException unparsable) { return null; }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    private static WebCommandResolver.Resolution outcome(boolean ok, String command, String text) {
        return new WebCommandResolver.Resolution(ok ? WebCommandResolver.Status.COMPLETED
                : WebCommandResolver.Status.INVALID, command, text, null);
    }
}
