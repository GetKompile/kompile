/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a worker's tokens came from, on every route: what Kompile put in its startup context
 * (each section and where it was loaded from), what the provider added on top (the measured
 * first request minus what Kompile sent), and then every request and every event that grew
 * the context: tool results, tool loads (ToolSearch, activate_tools) and skill loads.
 *
 * <p>Sizes Kompile controls are counted in characters and shown with a ≈chars/4 token
 * estimate; request usage is the provider's measured count. The record is saved per worker
 * under {@code ~/.kompile/subagents/breakdowns/<id>.json}, so {@code /subagent-breakdown}
 * and {@code task_transcript action=breakdown} can show it during and after the run, from
 * any Kompile process.</p>
 */
public final class SubagentBreakdown {

    /** One piece of the startup context Kompile sent. */
    public record Section(String name, String source, long chars) { }

    /**
     * One provider request's measured usage. {@code costUsd} is what it cost at the route's price;
     * null when the price table has no rate for the route, shown as unpriced, never as $0.
     */
    public record Request(int index, long input, long output, long cacheRead, long cacheCreation, double billed,
                          Double costUsd) {
        Request(int index, long input, long output, long cacheRead, long cacheCreation, double billed) {
            this(index, input, output, cacheRead, cacheCreation, billed, null);
        }

        long context() { return input + cacheRead + cacheCreation; }
    }

    /** One event that grew the context: a tool result, a tool load or a skill load. */
    public record Event(int afterRequest, String kind, String name, String detail, long chars, boolean error) { }

    public static final String TOOL_RESULT = "tool_result";
    public static final String TOOL_LOAD = "tool_load";
    public static final String SKILL_LOAD = "skill_load";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TOOL_REFERENCE = Pattern.compile("\"tool_name\"\\s*:\\s*\"([^\"]+)\"");

    private final String id;
    private volatile String label = "";
    private volatile String route = "";
    private volatile String model = "";
    private volatile List<String> preloadTools = List.of();
    private final List<Section> sections = new ArrayList<>();
    /** Startup files the runtime loads on its own: inside "added by the provider runtime", not sent by Kompile. */
    private final List<Section> runtimeLoaded = new ArrayList<>();
    private final List<Request> requests = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private volatile String stopReason;
    /** The session that ran this worker (e.g. an MCP task's kompile-task-… session), so lookups by it work too. */
    private volatile String parentSessionId = "";

    public void parentSession(String sessionId) {
        this.parentSessionId = sessionId == null ? "" : sessionId;
    }

    /** The project the worker ran in, so a project-scoped reader (the web chat) lists only its own. */
    private volatile String workingDirectory = "";

    public void workingDirectory(Path directory) {
        this.workingDirectory = directory == null ? "" : directory.toAbsolutePath().normalize().toString();
    }

    /** Whether this worker recorded {@code project} as its working directory (same real path). */
    boolean ranIn(Path project) {
        if (project == null || workingDirectory.isBlank()) return false;
        try {
            return Path.of(workingDirectory).toRealPath().equals(project.toRealPath());
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    /** Antigravity settles usage once per turn: each recorded entry is a whole turn's total, not one request. */
    private volatile boolean usagePerTurn;

    public void usagePerTurn() {
        this.usagePerTurn = true;
    }

    /** Kompile's prompt replaced the runtime's own system prompt (WorkerVendorPrompt). */
    private volatile boolean vendorPromptReplaced;

    public void vendorPromptReplaced() {
        this.vendorPromptReplaced = true;
    }

    public SubagentBreakdown(String id) {
        this.id = id;
    }

    public String id() { return id; }

    public synchronized void describe(String label, String route, String model, List<String> preloadTools) {
        this.label = label == null ? "" : label;
        this.route = route == null ? "" : route;
        this.model = model == null ? "" : model;
        this.preloadTools = preloadTools == null ? List.of() : List.copyOf(preloadTools);
    }

    public synchronized void addSection(String name, String source, String content) {
        if (content == null || content.isBlank()) return;
        sections.add(new Section(name, source == null ? "" : source, content.length()));
    }

    public synchronized void addSection(String name, String source, long chars) {
        if (chars <= 0) return;
        sections.add(new Section(name, source == null ? "" : source, chars));
    }

    public synchronized void addRuntimeLoaded(String name, String source, long chars) {
        if (chars <= 0) return;
        runtimeLoaded.add(new Section(name, source == null ? "" : source, chars));
    }

    /**
     * One request's usage. A report carrying only output tokens is the rest of the previous
     * request (Claude Code reports a request's start, then its final output count), so it is
     * merged into that request rather than counted as another one.
     */
    public synchronized void recordRequest(long input, long output, long cacheRead, long cacheCreation, double billed) {
        recordRequest(input, output, cacheRead, cacheCreation, billed, 0, 0, null, null, null);
    }

    /**
     * One request's usage, priced on its route. {@code cacheWrite5m} and {@code cacheWrite1h} are the
     * cache writes whose lifetime the provider reported; the writes it did not split take the
     * {@code source}'s default lifetime. A route the price table has no rate for is recorded unpriced.
     */
    public synchronized void recordRequest(long input, long output, long cacheRead, long cacheCreation, double billed,
                                           long cacheWrite5m, long cacheWrite1h, String provider, String model,
                                           String source) {
        Double cost = priced(input, output, cacheRead, cacheCreation, cacheWrite5m, cacheWrite1h,
                provider, model, source);
        if (input == 0 && cacheRead == 0 && cacheCreation == 0 && !requests.isEmpty()) {
            Request last = requests.remove(requests.size() - 1);
            requests.add(new Request(last.index(), last.input(), last.output() + output, last.cacheRead(),
                    last.cacheCreation(), last.billed() + billed,
                    last.costUsd() == null || cost == null ? null : last.costUsd() + cost));
            return;
        }
        requests.add(new Request(requests.size() + 1, input, output, cacheRead, cacheCreation, billed, cost));
    }

    /**
     * Classify and record a finished tool call. ToolSearch and activate_tools are tool loads,
     * {@code skill_manager action=get_skill} is a skill load; anything else is a tool result.
     */
    public synchronized void recordTool(String rawName, String input, String output, boolean error) {
        // An Antigravity lazy call (call_mcp_tool) is recorded as the Kompile tool it ran.
        SubagentToolPreload.Call call = SubagentToolPreload.unwrap(rawName, parse(input));
        String bare = call.tool();
        long chars = output == null ? 0 : output.length();
        int after = requests.size();
        JsonNode args = call.arguments() != null && call.arguments().isObject() ? call.arguments() : null;
        if ("toolsearch".equals(bare)) {
            String query = args == null ? "" : args.path("query").asText("");
            List<String> loaded = new ArrayList<>();
            if (output != null) {
                Matcher m = TOOL_REFERENCE.matcher(output);
                while (m.find()) loaded.add(SubagentToolPreload.bareToolId(m.group(1)));
            }
            String detail = loaded.isEmpty() ? "query " + query : String.join(", ", loaded);
            events.add(new Event(after, TOOL_LOAD, "ToolSearch", detail, chars, error));
            return;
        }
        if ("activate_tools".equals(bare)) {
            String group = args == null ? "" : args.path("group").asText("");
            String action = args == null ? "" : args.path("action").asText("");
            events.add(new Event(after, TOOL_LOAD, "activate_tools",
                    (action.isEmpty() ? "" : action + " ") + group, chars, error));
            return;
        }
        String action = args == null ? "" : args.path("action").asText("").toLowerCase(Locale.ROOT);
        if ("skill_manager".equals(bare) && ("get_skill".equals(action) || "expand_template".equals(action))) {
            // Both put a skill's body into the worker's context: that is the load to tune.
            String skill = firstText(args, "name", "skill", "skill_name", "id");
            events.add(new Event(after, SKILL_LOAD, skill.isEmpty() ? "(unnamed)" : skill,
                    "skill_manager " + action, chars, error));
            return;
        }
        events.add(new Event(after, TOOL_RESULT, bare, "", chars, error));
    }

    public synchronized void stopped(String reason) {
        this.stopReason = reason;
    }

    /** The most recent thing the run did, phrased for a stop reason; null before anything happened. */
    public synchronized String lastEvent() {
        Event event = events.isEmpty() ? null : events.get(events.size() - 1);
        Request request = requests.isEmpty() ? null : requests.get(requests.size() - 1);
        String eventText = event == null ? null : describe(event);
        String requestText = request == null ? null
                : "request " + request.index() + " charged " + kilo(request.billed()) + " billed-equivalent tokens"
                + " (context " + kilo(request.context()) + ")";
        if (eventText == null) return requestText;
        if (request == null || request.index() <= event.afterRequest()) return eventText;
        return eventText + "; then " + requestText;
    }

    private static String describe(Event event) {
        String size = event.chars() > 0 ? " (" + kilo(event.chars()) + " chars ≈ " + kilo(event.chars() / 4.0) + " tokens)" : "";
        String failed = event.error() ? " [error]" : "";
        return switch (event.kind()) {
            case SKILL_LOAD -> "skill \"" + event.name() + "\" loaded" + size + failed;
            case TOOL_LOAD -> event.name() + " loaded " + event.detail() + size + failed;
            default -> "tool " + event.name() + " returned" + size + failed;
        };
    }

    /** The text the user sees: startup, provider overhead, requests and the heaviest events. */
    public synchronized String render() {
        StringBuilder out = new StringBuilder();
        out.append("Subagent ").append(id);
        if (!label.isBlank()) out.append(" (").append(label).append(")");
        out.append("\nRoute: ").append(route.isBlank() ? "unknown" : route)
                .append(model.isBlank() ? "" : "  model " + model);
        if (!preloadTools.isEmpty()) out.append("\nPreloaded tools: ").append(String.join(", ", preloadTools));

        long sentChars = 0;
        out.append("\n\nStartup context Kompile sent (≈ chars/4):");
        for (Section s : sections) {
            sentChars += s.chars();
            out.append("\n  ").append(pad(s.name(), 30)).append(pad("≈" + kilo(s.chars() / 4.0), 9))
                    .append(s.source().isBlank() ? "" : "  " + s.source());
        }
        out.append("\n  ").append(pad("total", 30)).append("≈").append(kilo(sentChars / 4.0));

        if (!requests.isEmpty()) {
            Request first = requests.get(0);
            long measured = first.context();
            long provider = Math.max(0, measured - Math.round(sentChars / 4.0));
            out.append(usagePerTurn ? "\n\nFirst turn (measured, all of its requests): " : "\n\nFirst request (measured): ")
                    .append(kilo(measured)).append(" tokens of context");
            out.append("\nAdded by the provider runtime: ≈").append(kilo(provider))
                    .append(" (measured minus what Kompile sent: ").append(providerNote()).append(")");
        }
        if (!runtimeLoaded.isEmpty()) {
            out.append("\nLoaded by the runtime itself, not sent by Kompile (≈ chars/4):");
            for (Section s : runtimeLoaded) {
                out.append("\n  ").append(pad(s.name(), 30)).append(pad("≈" + kilo(s.chars() / 4.0), 9))
                        .append(s.source().isBlank() ? "" : "  " + s.source());
            }
        }

        double billed = 0;
        out.append(usagePerTurn ? "\n\nTurns (measured; Antigravity reports usage per turn):" : "\n\nRequests (measured):");
        for (Request r : requests) {
            billed += r.billed();
            out.append("\n  #").append(pad(Integer.toString(r.index()), 4))
                    .append("context ").append(pad(kilo(r.context()), 8))
                    .append("output ").append(pad(kilo(r.output()), 7))
                    .append("billed ").append(pad(kilo(r.billed()), 8))
                    .append("cost ").append(pad(costText(r.costUsd()), 10));
            List<Event> before = new ArrayList<>();
            for (Event e : events) if (e.afterRequest() == r.index() - 1) before.add(e);
            if (!before.isEmpty()) {
                long added = before.stream().mapToLong(Event::chars).sum();
                out.append("  after ").append(before.size()).append(" event")
                        .append(before.size() == 1 ? "" : "s").append(" (+≈").append(kilo(added / 4.0)).append(")");
            }
        }
        out.append("\n  total billed-equivalent ").append(kilo(billed));

        out.append("\n  total cost ").append(totalCostText());

        Map<String, long[]> byTool = new TreeMap<>();
        List<Event> skills = new ArrayList<>();
        List<Event> loads = new ArrayList<>();
        for (Event e : events) {
            switch (e.kind()) {
                case SKILL_LOAD -> skills.add(e);
                case TOOL_LOAD -> loads.add(e);
                default -> {
                    long[] agg = byTool.computeIfAbsent(e.name(), k -> new long[2]);
                    agg[0]++;
                    agg[1] += e.chars();
                }
            }
        }
        out.append("\n\nSkill loads:");
        if (skills.isEmpty()) out.append(" none");
        for (Event e : skills) {
            out.append("\n  ").append(pad(e.name(), 30)).append("≈").append(kilo(e.chars() / 4.0))
                    .append(" tokens  before request #").append(e.afterRequest() + 1);
        }
        out.append("\n\nTool loads:");
        if (loads.isEmpty()) out.append(" none");
        for (Event e : loads) {
            out.append("\n  ").append(e.name()).append(" ").append(e.detail())
                    .append("  ≈").append(kilo(e.chars() / 4.0)).append(" tokens");
        }
        out.append("\n\nTool results by tool:");
        if (byTool.isEmpty()) out.append(" none");
        byTool.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]))
                .forEach(entry -> out.append("\n  ").append(pad(entry.getKey(), 24))
                        .append(pad(entry.getValue()[0] + "x", 6)).append("≈")
                        .append(kilo(entry.getValue()[1] / 4.0)).append(" tokens"));
        if (stopReason != null && !stopReason.isBlank()) out.append("\n\nStopped: ").append(stopReason);
        String last = lastEvent();
        if (last != null) out.append("\nLast event: ").append(last);
        return out.toString();
    }

    private String providerNote() {
        String r = route.toLowerCase(Locale.ROOT);
        if (r.contains("claude-code")) {
            return vendorPromptReplaced
                    ? "CLAUDE.md files, the deferred-tool list and preloaded tool schemas; Claude Code's own prompt"
                    + " and auto-memory were replaced (vendor-prompt replace)"
                    : "Claude Code's own system prompt, CLAUDE.md files, auto-memory, the deferred-tool list and preloaded tool schemas";
        }
        if (r.contains("opencode")) {
            return vendorPromptReplaced
                    ? "OpenCode's environment block, project instruction files and the listed Kompile tool schemas;"
                    + " OpenCode's own prompt was replaced (vendor-prompt replace)"
                    : "OpenCode's system prompt, project instruction files and the listed Kompile tool schemas";
        }
        if (r.contains("|agy|")) {
            return "Antigravity's system prompt, project AGENTS.md files and the eager Kompile tool schemas";
        }
        return "tool definitions and the provider's framing";
    }

    // ── persistence ─────────────────────────────────────────────────────────────

    public static Path directory() {
        return KompileHome.homeDirectory().toPath().resolve("subagents").resolve("breakdowns");
    }

    public static Path fileFor(String id) {
        return directory().resolve(safe(id) + ".json");
    }

    /** Save to {@link #fileFor}; a failure is reported, never thrown, since it must not stop the run. */
    public void save() {
        try {
            ObjectNode root;
            synchronized (this) {
                root = toJson();
            }
            Path target = fileFor(id);
            Files.createDirectories(target.getParent());
            Path temp = Files.createTempFile(target.getParent(), "breakdown-", ".tmp");
            try {
                JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
                try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
            } finally { Files.deleteIfExists(temp); }
        } catch (IOException | RuntimeException unwritable) {
            System.err.println("Warning: subagent breakdown not saved: " + unwritable.getMessage());
        }
    }

    private ObjectNode toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("id", id).put("label", label).put("route", route).put("model", model)
                .put("parentSessionId", parentSessionId).put("workingDirectory", workingDirectory)
                .put("usagePerTurn", usagePerTurn)
                .put("vendorPromptReplaced", vendorPromptReplaced);
        ArrayNode preload = root.putArray("preloadTools");
        preloadTools.forEach(preload::add);
        ArrayNode s = root.putArray("sections");
        for (Section section : sections) {
            s.addObject().put("name", section.name()).put("source", section.source()).put("chars", section.chars());
        }
        ArrayNode loaded = root.putArray("runtimeLoaded");
        for (Section section : runtimeLoaded) {
            loaded.addObject().put("name", section.name()).put("source", section.source()).put("chars", section.chars());
        }
        ArrayNode r = root.putArray("requests");
        for (Request req : requests) {
            ObjectNode node = r.addObject().put("index", req.index()).put("input", req.input()).put("output", req.output())
                    .put("cacheRead", req.cacheRead()).put("cacheCreation", req.cacheCreation())
                    .put("billed", req.billed());
            if (req.costUsd() != null) node.put("costUsd", req.costUsd());
        }
        ArrayNode e = root.putArray("events");
        for (Event ev : events) {
            e.addObject().put("afterRequest", ev.afterRequest()).put("kind", ev.kind()).put("name", ev.name())
                    .put("detail", ev.detail()).put("chars", ev.chars()).put("error", ev.error());
        }
        if (stopReason != null) root.put("stopReason", stopReason);
        return root;
    }

    /** The saved breakdown of {@code id}, or null when none exists. */
    public static SubagentBreakdown load(String id) throws IOException {
        Path file = fileFor(id);
        if (!Files.isRegularFile(file)) return null;
        JsonNode root = JSON.readTree(file.toFile());
        SubagentBreakdown b = new SubagentBreakdown(root.path("id").asText(id));
        List<String> preload = new ArrayList<>();
        root.path("preloadTools").forEach(n -> preload.add(n.asText()));
        b.describe(root.path("label").asText(""), root.path("route").asText(""),
                root.path("model").asText(""), preload);
        b.parentSession(root.path("parentSessionId").asText(""));
        b.workingDirectory = root.path("workingDirectory").asText("");
        root.path("sections").forEach(n -> b.sections.add(new Section(n.path("name").asText(),
                n.path("source").asText(""), n.path("chars").asLong())));
        root.path("runtimeLoaded").forEach(n -> b.runtimeLoaded.add(new Section(n.path("name").asText(),
                n.path("source").asText(""), n.path("chars").asLong())));
        root.path("requests").forEach(n -> b.requests.add(new Request(n.path("index").asInt(),
                n.path("input").asLong(), n.path("output").asLong(), n.path("cacheRead").asLong(),
                n.path("cacheCreation").asLong(), n.path("billed").asDouble(),
                n.hasNonNull("costUsd") ? Double.valueOf(n.get("costUsd").asDouble()) : null)));
        root.path("events").forEach(n -> b.events.add(new Event(n.path("afterRequest").asInt(),
                n.path("kind").asText(), n.path("name").asText(), n.path("detail").asText(""),
                n.path("chars").asLong(), n.path("error").asBoolean())));
        if (root.hasNonNull("stopReason")) b.stopReason = root.get("stopReason").asText();
        if (root.path("usagePerTurn").asBoolean(false)) b.usagePerTurn = true;
        if (root.path("vendorPromptReplaced").asBoolean(false)) b.vendorPromptReplaced = true;
        return b;
    }

    /** The ids with a saved breakdown, newest first. */
    public static List<String> savedIds() {
        List<String> ids = new ArrayList<>();
        Path dir = directory();
        if (!Files.isDirectory(dir)) return ids;
        try (var files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .sorted((a, b) -> Long.compare(b.toFile().lastModified(), a.toFile().lastModified()))
                    .forEach(p -> {
                        String name = p.getFileName().toString();
                        ids.add(name.substring(0, name.length() - ".json".length()));
                    });
        } catch (IOException ignored) {
            // An unreadable directory lists nothing.
        }
        return ids;
    }

    public static final String COMMAND_HELP = "Usage: /subagent-breakdown [subagent-id|latest]\n"
            + "Where a subagent's tokens came from: each startup section Kompile sent and its source, what the\n"
            + "provider runtime added, every request, skill loads, tool loads and tool results by size.\n"
            + "Bare: list recent subagents with a breakdown.";

    /**
     * The {@code /subagent-breakdown} command (also {@code task_transcript action=breakdown}):
     * bare lists recent runs; an id (or a unique prefix, or {@code latest}) renders one.
     */
    public static String command(String arguments) {
        return command(arguments, savedIds(), "");
    }

    /**
     * Structured summaries of recent subagent breakdowns recorded for {@code project} (newest first),
     * bounded to {@code limit}. Leaves {@code costUsd} null when any request had no price rate.
     */
    public static List<ObjectNode> summariesForProject(Path project, int limit) {
        int cap = Math.max(1, Math.min(limit, 100));
        List<ObjectNode> out = new ArrayList<>();
        for (String id : savedIds()) {
            if (out.size() >= cap) break;
            try {
                SubagentBreakdown b = load(id);
                if (b == null || !b.ranIn(project)) continue;
                long input = 0;
                long output = 0;
                double billed = 0;
                boolean anyCost = false;
                boolean allPriced = true;
                double totalCost = 0;
                int reqCount;
                int evCount;
                synchronized (b) {
                    reqCount = b.requests.size();
                    evCount = b.events.size();
                    for (Request req : b.requests) {
                        input += req.input();
                        output += req.output();
                        billed += req.billed();
                        if (req.costUsd() != null) {
                            anyCost = true;
                            totalCost += req.costUsd();
                        } else {
                            allPriced = false;
                        }
                    }
                }
                ObjectNode row = JSON.createObjectNode();
                row.put("id", b.id);
                row.put("label", b.label == null ? "" : b.label);
                row.put("route", b.route == null ? "" : b.route);
                row.put("model", b.model == null ? "" : b.model);
                row.put("parentSessionId", b.parentSessionId == null ? "" : b.parentSessionId);
                row.put("requestCount", reqCount);
                row.put("eventCount", evCount);
                row.put("inputTokens", input);
                row.put("outputTokens", output);
                row.put("billedTokens", Math.round(billed));
                if (anyCost && allPriced) {
                    row.put("costUsd", totalCost);
                } else {
                    row.putNull("costUsd");
                }
                if (b.stopReason != null) {
                    row.put("stopReason", b.stopReason);
                } else {
                    row.putNull("stopReason");
                }
                out.add(row);
            } catch (IOException | RuntimeException unreadable) {
                // Unreadable records cannot prove project ownership; skip them.
            }
        }
        return out;
    }

    /**
     * {@link #command(String)} limited to workers that recorded {@code project} as their working
     * directory: the web chat's view, which must not read other projects' runs. Breakdowns saved
     * before the directory was recorded are not listed.
     */
    public static String commandForProject(String arguments, Path project) {
        List<String> ids = new ArrayList<>();
        for (String id : savedIds()) {
            try {
                SubagentBreakdown b = load(id);
                if (b != null && b.ranIn(project)) ids.add(id);
            } catch (IOException | RuntimeException unreadable) {
                // An unreadable record has no provable project; leave it out.
            }
        }
        return command(arguments, ids, " for this project");
    }

    private static String command(String arguments, List<String> ids, String scope) {
        String arg = arguments == null ? "" : arguments.strip();
        if (arg.equalsIgnoreCase("help")) return COMMAND_HELP;
        if (arg.isEmpty()) {
            if (ids.isEmpty()) return "No subagent breakdowns" + scope + " yet. They are recorded for every Kompile subagent run.";
            StringBuilder out = new StringBuilder("Recent subagents (newest first) — /subagent-breakdown <id>:");
            for (String id : ids.subList(0, Math.min(15, ids.size()))) {
                String summary = "";
                try {
                    SubagentBreakdown b = load(id);
                    if (b != null) {
                        double billed;
                        synchronized (b) {
                            billed = b.requests.stream().mapToDouble(Request::billed).sum();
                        }
                        summary = "  " + (b.label.isBlank() ? "" : b.label + "  ") + b.route
                                + "  " + kilo(billed) + " billed" + (b.stopReason == null ? "" : "  [stopped]");
                    }
                } catch (IOException | RuntimeException unreadable) {
                    summary = "  (unreadable)";
                }
                out.append("\n  ").append(id).append(summary);
            }
            return out.toString();
        }
        String match = null;
        if (arg.equalsIgnoreCase("latest")) {
            match = ids.isEmpty() ? null : ids.get(0);
        } else if (ids.contains(safe(arg))) {
            match = safe(arg);
        } else {
            for (String id : ids) {
                if (id.startsWith(arg)) {
                    if (match != null) return "More than one subagent id starts with " + arg + "; give more of it.";
                    match = id;
                }
            }
            if (match == null) {
                // The session that ran the worker (an MCP task's kompile-task-… id).
                for (String id : ids) {
                    try {
                        SubagentBreakdown b = load(id);
                        if (b != null && arg.equals(b.parentSessionId)) { match = id; break; }
                    } catch (IOException | RuntimeException ignored) {
                        // Skip an unreadable record.
                    }
                }
            }
        }
        if (match == null) return "No breakdown for subagent " + arg + ". Bare /subagent-breakdown lists them.";
        try {
            SubagentBreakdown b = load(match);
            return b == null ? "No breakdown for subagent " + arg + "." : b.render();
        } catch (IOException | RuntimeException unreadable) {
            return "Breakdown for " + match + " is unreadable: " + unreadable.getMessage();
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    private static String safe(String id) {
        return id == null ? "unknown" : id.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static JsonNode parse(String input) {
        if (input == null || input.isBlank()) return null;
        try {
            JsonNode node = JSON.readTree(input);
            return node != null && node.isObject() ? node : null;
        } catch (IOException | RuntimeException notJson) {
            return null;
        }
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = node.path(field).asText("");
            if (!value.isBlank()) return value;
        }
        return "";
    }

    /** The price of one request's share of the usage, or null when its route has no rate. */
    private static Double priced(long input, long output, long cacheRead, long cacheCreation, long cacheWrite5m,
                                 long cacheWrite1h, String provider, String model, String source) {
        long write = Math.max(0, cacheCreation);
        long w1 = Math.min(write, Math.max(0, cacheWrite1h));
        long w5 = Math.min(write - w1, Math.max(0, cacheWrite5m));
        return ModelPriceCatalog.shared().price(provider, model, source, Math.max(0, input), Math.max(0, output),
                        Math.max(0, cacheRead), w5, w1, write - w5 - w1)
                .map(ModelPriceCatalog.Cost::totalUsd)
                .orElse(null);
    }

    /** {@code $x.xxxx}, or {@code unpriced} for a request with no rate: never a zero. */
    private static String costText(Double usd) {
        return usd == null ? "unpriced" : String.format(Locale.ROOT, "$%.4f", usd);
    }

    /** The run's cost: the priced requests' sum, with the unpriced count beside it. */
    private String totalCostText() {
        double usd = 0;
        int unpriced = 0;
        for (Request r : requests) {
            if (r.costUsd() == null) unpriced++;
            else usd += r.costUsd();
        }
        if (unpriced == 0) return costText(usd);
        if (unpriced == requests.size()) return "unpriced";
        return costText(usd) + " (+" + unpriced + " unpriced)";
    }

    static String kilo(double value) {
        return value >= 1000 ? String.format(Locale.ROOT, "%.1fk", value / 1000.0) : Long.toString(Math.round(value));
    }

    private static String pad(String text, int width) {
        String t = text == null ? "" : text;
        return t.length() >= width ? t + " " : t + " ".repeat(width - t.length());
    }
}
