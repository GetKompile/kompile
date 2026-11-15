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
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.gc.GcConfig;
import ai.kompile.cli.common.gc.GcOptions;
import ai.kompile.cli.common.gc.GcReport;
import ai.kompile.cli.common.gc.GcResult;
import ai.kompile.cli.common.gc.GcService;
import ai.kompile.cli.main.chat.ConversationSearchIndex;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.MemoryCompactor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Model-facing garbage collection: sizes the Kompile home's stores, then cleans the ones
 * gc owns (chat archives, trash, journals, logs, temp files, search index, memory) in one
 * report. Dry run unless the caller passes apply=true, and subagents are refused outright:
 * cleanup decisions belong to the interactive session that owns the data.
 */
public class GcTool implements CliTool {

    private static final String SEARCH_INDEX = ".search-index.db";
    private static final Set<String> ACTIONS = Set.of("report", "run", "purge", "restore", "pin", "unpin");
    private static final Set<String> EXTRA_TARGETS = Set.of("search-index", "memory");

    private final ObjectMapper mapper;
    private final GcService service;

    public GcTool(ObjectMapper mapper) {
        this.mapper = mapper;
        this.service = GcService.withDefaultTargets();
    }

    @Override public String id() { return "gc"; }

    @Override
    public String description() {
        return "Garbage-collect the Kompile home. Actions: report (dry run, always safe), run "
                + "(clean reversible targets: chats, trash, journals, logs, temp, session-tmp), purge "
                + "(IRREVERSIBLE: delete packed chat archives past the grace period and compact "
                + "journals/index), restore <sessionId>, pin/unpin <sessionId>. session-tmp cleans "
                + "per-session scratch dirs (conversations/<id>/tmp) written by the /tmp write-ban "
                + "redirect: pass session_id to empty one session's scratch now, otherwise scratch "
                + "idle past sessionTmpMaxIdleDays is swept (the current session is protected). "
                + "search-index and memory are optional targets. Without apply=true, run/purge is a "
                + "dry run that only reports.";
    }

    @Override
    public String compactHint() {
        return "gc action=report|run|purge|restore|pin|unpin [targets=...] [apply=true] — "
                + "report is the safe default; apply=true is required for real deletion";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.DESTRUCTIVE;
    }

    @Override public String permissionKey() { return "gc"; }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        addEnumProp(props, "action", "report | run | purge | restore | pin | unpin", true);
        addArrayProp(props, "targets", "Target ids to include in run/purge (chats, trash, journals, "
                + "logs, temp, session-tmp, search-index, memory); omitted = all default-selected");
        addBooleanProp(props, "apply", "Required true for run/purge to change anything; false = dry run (default)");
        addIntegerProp(props, "older_than_days", "Archive sessions idle longer than this (chats target)");
        addIntegerProp(props, "grace_days", "Purge only archives retired more than this many days ago (>=1)");
        addStringProp(props, "session_id", "Session id for restore/pin/unpin; for run/purge with "
                + "targets=session-tmp, the conversation whose scratch dir to clean ('current' = this session)");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Garbage-collect Kompile home stores");
        if (context.getAgent() != null && context.getAgent().isSubagent()) {
            throw new ToolExecutionException(
                    "gc is denied to subagents: cleanup decisions belong to the interactive session", true);
        }

        String action = params.path("action").asText("").toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown action '" + action + "'. Valid actions: "
                    + String.join(", ", ACTIONS.stream().sorted().toList()));
        }

        Path kompileHome = KompileHome.homeDirectory().toPath();
        Path workingDirectory = context.getWorkingDirectory();

        try {
            return switch (action) {
                case "report" -> report(context, kompileHome, workingDirectory);
                case "run", "purge" -> runOrPurge(context, params, kompileHome, workingDirectory,
                        action.equals("purge"));
                case "restore" -> restore(params, kompileHome);
                case "pin" -> setPinned(params, kompileHome, true);
                case "unpin" -> setPinned(params, kompileHome, false);
                default -> ToolResult.error("Unhandled action: " + action);
            };
        } catch (IOException | IllegalArgumentException e) {
            return ToolResult.error("gc failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ actions

    private ToolResult report(ToolContext context, Path kompileHome, Path workingDirectory) throws IOException {
        GcReport gcReport = GcService.withDefaultTargets().report(options(context, kompileHome, workingDirectory, null));
        List<GcResult> results = new ArrayList<>(gcReport.results());
        results.add(searchIndexResult(kompileHome, true, List.of()));
        results.add(memoryResult(kompileHome, workingDirectory, true, false));
        return ToolResult.success("gc report (dry run)", gcReport.render()
                + renderExtra(results.subList(gcReport.results().size(), results.size())));
    }

    private ToolResult runOrPurge(ToolContext context, JsonNode params, Path kompileHome, Path workingDirectory,
                                  boolean purge) throws IOException {
        boolean apply = params.path("apply").asBoolean(false);
        List<String> targetIds = stringList(params.path("targets"));
        GcOptions options = options(context, kompileHome, workingDirectory, params);
        GcService service = serviceFor(targetIds);

        GcReport gcReport = service.run(targetIds, options, !apply);
        StringBuilder text = new StringBuilder(gcReport.render());

        if (targetIds == null || targetIds.contains("search-index")) {
            GcResult index = searchIndexResult(kompileHome, !apply,
                    purge ? List.of("purge drops retired rows and rebuilds the projection; the index is rebuildable")
                          : List.of());
            text.append(renderExtra(List.of(index)));
        }
        if (targetIds == null || targetIds.contains("memory")) {
            GcResult memory = memoryResult(kompileHome, workingDirectory, !apply, apply);
            text.append(renderExtra(List.of(memory)));
        }
        if (!apply) text.append("Pass apply=true to actually clean.\n");
        return ToolResult.success((purge ? "gc purge" : "gc run") + (apply ? "" : " (dry run)"),
                text.toString(), Map.of("targets", service.targets().stream().map(t -> t.id()).toList()));
    }

    private ToolResult restore(JsonNode params, Path kompileHome) throws IOException {
        String id = params.path("session_id").asText("").trim();
        if (id.isEmpty()) return ToolResult.error("session_id is required for restore");
        Path conversations = kompileHome.resolve("conversations");
        ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention.restore(conversations.toFile(), id);
        return ToolResult.success("gc restore", "Restored session " + id + " from trash.");
    }

    private ToolResult setPinned(JsonNode params, Path kompileHome, boolean pinned) throws IOException {
        String id = params.path("session_id").asText("").trim();
        if (id.isEmpty()) return ToolResult.error("session_id is required for pin/unpin");
        Path conversations = kompileHome.resolve("conversations");
        ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention.setPinned(
                conversations.toFile(), id, pinned);
        return ToolResult.success(pinned ? "gc pin" : "gc unpin",
                (pinned ? "Pinned" : "Unpinned") + " session " + id
                        + (pinned ? " (excluded from retention)" : ""));
    }

    // ----------------------------------------------------------------- helpers

    private GcOptions options(ToolContext context, Path kompileHome, Path workingDirectory, JsonNode params) {
        GcConfig config = GcConfig.load();
        String explicitSession = params != null ? params.path("session_id").asText("").trim() : "";
        if ("current".equalsIgnoreCase(explicitSession)) explicitSession = context.getSessionId();
        GcOptions.GcOptionsBuilder builder = GcOptions.builder()
                .kompileHome(kompileHome)
                .workingDirectory(workingDirectory)
                .chatMaxAgeDays(params != null && params.hasNonNull("older_than_days")
                        ? params.path("older_than_days").asLong() : config.chatMaxAgeDays)
                .chatMaxTotalMb(config.chatMaxTotalMb)
                .chatMaxPerSource(config.chatMaxPerSource)
                .trashGraceDays(params != null && params.hasNonNull("grace_days")
                        ? Math.max(1, params.path("grace_days").asLong()) : config.trashGraceDays)
                .sessionTmpMaxIdleDays(config.sessionTmpMaxIdleDays)
                .explicitSessionTmpId(explicitSession.isEmpty() ? null : explicitSession)
                .currentSessionId(context.getSessionId());
        return builder.build();
    }

    /** The default service, restricted to names the caller listed; unknown names throw. */
    private GcService serviceFor(List<String> targetIds) {
        GcService service = GcService.withDefaultTargets();
        if (targetIds != null) for (String id : targetIds) {
            if (EXTRA_TARGETS.contains(id)) continue;
            service.target(id).orElseThrow(() -> new IllegalArgumentException(
                    "Unknown gc target: " + id + ". Valid: chats, trash, journals, logs, temp, "
                            + "session-tmp, search-index, memory, models, components, native-libs, "
                            + "code-index, lib, backups, cache"));
        }
        return service;
    }

    /**
     * search-index: projection rows and free pages of the SQLite index. A real run drops
     * retired sessions' rows and rebuilds; VACUUM follows in the CLI command, not here,
     * because the index may be open in this process.
     */
    private GcResult searchIndexResult(Path kompileHome, boolean dryRun, List<String> notes) throws IOException {
        Path database = kompileHome.resolve("conversations").resolve(SEARCH_INDEX);
        long bytes = Files.isRegularFile(database) ? Files.size(database) : 0;
        List<String> allNotes = new ArrayList<>(notes);
        if (bytes == 0) {
            allNotes.add("no search index present; it is rebuilt from conversation sources on demand");
            return new GcResult("search-index", dryRun, 0, 0, 0, allNotes, List.of());
        }
        if (dryRun) {
            allNotes.add("the index is rebuildable; purge drops retired sessions' rows and the "
                    + "space is reclaimed when the projection is next rebuilt or vacuumed");
            return new GcResult("search-index", true, bytes, 0, 0, allNotes, List.of());
        }
        try {
            new ConversationSearchIndex(kompileHome.resolve("conversations")).rebuild();
            allNotes.add("rebuilt projections; retired sessions' rows are dropped");
            return new GcResult("search-index", false, bytes, 0, 0, allNotes, List.of());
        } catch (Exception failure) {
            allNotes.add("rebuild skipped: " + failure.getMessage());
            return new GcResult("search-index", false, bytes, 0, 0, allNotes, List.of());
        }
    }

    /**
     * memory: dedupe plan per scope via {@link MemoryCompactor}. A dry run reports the
     * plan; a real run applies it (the compactor keeps its own backup first).
     */
    private GcResult memoryResult(Path kompileHome, Path workingDirectory, boolean dryRun, boolean apply)
            throws IOException {
        List<String> notes = new ArrayList<>();
        long scanned = 0;
        int items = 0;
        List<String> failures = new ArrayList<>();
        for (String scope : List.of("project", "global")) {
            Path memDir = MemoryTool.memoryDirectory(scope, workingDirectory);
            if (!Files.isDirectory(memDir)) {
                notes.add(scope + " memory: nothing to compact");
                continue;
            }
            try {
                long before = dirSize(memDir);
                MemoryCompactor.Plan plan = apply ? MemoryCompactor.apply(memDir)
                        : MemoryCompactor.plan(memDir);
                scanned += before;
                items += plan.filesRemoved();
                notes.add(scope + " memory: " + (apply ? "removed " : "would remove ")
                        + plan.filesRemoved() + " duplicate(s) in " + plan.groups().size()
                        + " group(s)" + (apply ? "" : " (plan only)"));
            } catch (Exception failure) {
                failures.add(scope + " memory compact failed: " + failure.getMessage());
            }
        }
        if (dryRun && apply) notes.add("dry run: no memory files were changed");
        return new GcResult("memory", dryRun, scanned, 0, items, notes, failures);
    }

    private static long dirSize(Path path) throws IOException {
        if (path == null || !Files.isDirectory(path)) return 0;
        try (var stream = Files.walk(path)) {
            return stream.filter(Files::isRegularFile).mapToLong(p -> {
                try { return Files.size(p); } catch (IOException e) { return 0; }
            }).sum();
        }
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) return null;
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            String value = item.asText("").trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) values.add(value);
        }
        return values.isEmpty() ? null : values;
    }

    private static String renderExtra(List<GcResult> results) {
        StringBuilder text = new StringBuilder();
        for (GcResult result : results) {
            text.append(String.format(Locale.ROOT, "%-14s scanned %10s   items %d%n",
                    result.targetId(), GcReport.formatBytes(result.scannedBytes()), result.items()));
            for (String note : result.notes()) text.append("    ").append(note).append('\n');
            for (String failure : result.failures()) text.append("    FAILED: ").append(failure).append('\n');
        }
        return text.toString();
    }

    // ------------------------------------------------------------- schema props

    private static void addEnumProp(ObjectNode props, String name, String desc, boolean required) {
        ObjectNode p = props.putObject(name);
        p.put("type", "string");
        p.put("description", desc);
        p.putArray("enum").addAll(List.of("report", "run", "purge", "restore", "pin", "unpin")
                .stream().map(v -> com.fasterxml.jackson.databind.node.TextNode.valueOf(v)).toList());
    }

    private static void addArrayProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "array");
        p.put("description", desc);
        p.putObject("items").put("type", "string");
    }

    private static void addBooleanProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "boolean");
        p.put("description", desc);
    }

    private static void addIntegerProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "integer");
        p.put("minimum", 1);
        p.put("description", desc);
    }

    private static void addStringProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "string");
        p.put("description", desc);
    }
}
