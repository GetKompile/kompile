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
import ai.kompile.cli.common.gc.KnownProjects;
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
    private static final Set<String> EXTRA_TARGETS = Set.of("search-index", "memory", "drafts");
    private static final Set<String> IRREVERSIBLE_PURGE_TARGETS = Set.of("trash", "journals");
    private static final List<String> DEFAULT_PURGE_TARGETS = List.of("journals", "search-index");

    private final ObjectMapper mapper;

    public GcTool(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public static final String COMMAND_HELP = """
            /gc                                 Dry-run report of every store
            /gc --yes                           Clean default safe targets (shorthand for /gc run --yes)
            /gc run [targets...] [--yes]        Clean default targets (chats, logs, temp, session-tmp, process-output,
                                                aux-state, compress, native-libs) or only named targets
                                                Opt-in targets: cache, external-caches, search-index, memory, drafts
            /gc compress [--yes]                Losslessly compress archived chats & idle logs in place
            /gc chats [--older-than N] [--yes]  Archive and pack idle chat sessions (reversible)
            /gc purge [targets...] [--grace N] [--yes]
                                                Compact journals & search-index (conversations are never deleted
                                                unless 'trash --delete-conversations' is passed)
            /gc memory [--yes]                  Report or apply the memory dedupe plan (project + global)
            /gc drafts [--all-projects] [--yes] Repack loose JGit objects in .kompile/drafts.git
            /gc pin|unpin|restore <session-id>  Protect, unprotect, or restore a chat session
            Flags: --yes (-y, --apply, --dry-run=false) to apply | --dry-run to preview | --all-projects to include
                   every known project's .kompile (logs, process-output, aux-state, compress, cache, drafts)""";

    /** Returns true when {@code id} is a registered GcService target or one of GcTool's extra targets. */
    public static boolean isKnownTarget(String id) {
        if (id == null || id.isBlank()) return false;
        String norm = id.trim().toLowerCase(Locale.ROOT);
        return EXTRA_TARGETS.contains(norm) || GcService.withDefaultTargets().target(norm).isPresent();
    }

    /** Returns true when {@code id} requires {@code purge} rather than {@code run}. */
    public static boolean isIrreversiblePurgeTarget(String id) {
        return id != null && IRREVERSIBLE_PURGE_TARGETS.contains(id.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * A parsed {@code /gc} command line: the tool parameters to run, or the text to show instead
     * (help, usage, an unknown subcommand). {@code dryRunNotice} marks a run/purge/chats dry run.
     */
    public record Command(ObjectNode params, String message, boolean dryRunNotice) {
        public boolean runs() { return params != null; }

        /** Whether running it changes anything: an applied run/purge, or pin/unpin/restore. */
        public boolean changes() {
            if (params == null) return false;
            String action = params.path("action").asText();
            return Set.of("pin", "unpin", "restore").contains(action)
                    || (Set.of("run", "purge").contains(action) && params.path("apply").asBoolean(false));
        }
    }

    /** The {@code /gc} grammar shared by the terminal and web input. */
    public static Command parseCommand(String rest) {
        String[] parts = rest == null || rest.isBlank() ? new String[0] : rest.strip().split("\\s+");
        if (parts.length == 0) {
            ObjectNode params = new ObjectMapper().createObjectNode();
            params.put("action", "report");
            return new Command(params, null, false);
        }
        String sub = parts[0].toLowerCase(Locale.ROOT);
        if (sub.equals("help") || sub.equals("--help") || sub.equals("-h")) {
            return new Command(null, COMMAND_HELP, false);
        }
        // Bare flags without an action (e.g. "/gc --yes", "/gc --all-projects", "/gc --dry-run=false")
        if (sub.startsWith("-")) {
            return parseBareFlags(parts);
        }
        ObjectNode params = new ObjectMapper().createObjectNode();
        switch (sub) {
            case "report" -> {
                boolean allProjects = false;
                for (int i = 1; i < parts.length; i++) {
                    String token = parts[i].toLowerCase(Locale.ROOT);
                    if (token.equals("--all-projects")) allProjects = true;
                    else if (token.equals("--dry-run") || token.equals("--dry-run=true")) { /* already dry run */ }
                    else if (isApplyToken(token)) {
                        return new Command(null, "/gc report is read-only (dry run). "
                                + "To clean default targets, run: /gc --yes (or /gc run --yes).", false);
                    } else {
                        return new Command(null, "Unknown option for /gc report: '" + parts[i] + "'. Try /gc help.", false);
                    }
                }
                params.put("action", "report");
                if (allProjects) params.put("all_projects", true);
                return new Command(params, null, false);
            }
            case "run", "purge" -> {
                boolean purge = sub.equals("purge");
                params.put("action", purge ? "purge" : "run");
                boolean explicitApply = false;
                boolean explicitDryRun = false;
                boolean deleteConversations = false;
                boolean allProjects = false;
                List<String> targets = new ArrayList<>();
                long grace = -1;
                long older = -1;
                String sessionId = null;
                for (int i = 1; i < parts.length; i++) {
                    String raw = parts[i];
                    String token = raw.toLowerCase(Locale.ROOT);
                    if (isApplyToken(token)) explicitApply = true;
                    else if (isDryRunTrueToken(token)) explicitDryRun = true;
                    else if (token.equals("--delete-conversations")) deleteConversations = true;
                    else if (token.equals("--all-projects")) allProjects = true;
                    else if (token.startsWith("--grace=")) {
                        grace = parseDays(raw.substring("--grace=".length()));
                        if (grace <= 0) return new Command(null, "Invalid --grace value: " + raw + " (must be >= 1)", false);
                    } else if (token.equals("--grace")) {
                        if (i + 1 >= parts.length) return new Command(null, "Missing value for --grace", false);
                        grace = parseDays(parts[++i]);
                        if (grace <= 0) return new Command(null, "Invalid --grace value: " + parts[i] + " (must be >= 1)", false);
                    } else if (token.startsWith("--older-than=")) {
                        older = parseDays(raw.substring("--older-than=".length()));
                        if (older <= 0) return new Command(null, "Invalid --older-than value: " + raw + " (must be >= 1)", false);
                    } else if (token.equals("--older-than")) {
                        if (i + 1 >= parts.length) return new Command(null, "Missing value for --older-than", false);
                        older = parseDays(parts[++i]);
                        if (older <= 0) return new Command(null, "Invalid --older-than value: " + parts[i] + " (must be >= 1)", false);
                    } else if (token.startsWith("--session=")) {
                        sessionId = raw.substring("--session=".length()).trim();
                        if (sessionId.isEmpty()) return new Command(null, "Missing value for --session", false);
                    } else if (token.equals("--session")) {
                        if (i + 1 >= parts.length) return new Command(null, "Missing value for --session", false);
                        sessionId = parts[++i].trim();
                    } else if (token.startsWith("-")) {
                        return new Command(null, "Unknown option '" + raw + "'. Try /gc help.", false);
                    } else {
                        targets.add(token);
                    }
                }
                if (explicitApply && explicitDryRun) {
                    return new Command(null, "Cannot combine --yes/--apply with --dry-run=true.", false);
                }
                if (purge && targets.remove("chats") && targets.isEmpty()) {
                    // Chats go through run; dropping the only target must not widen the purge to every store.
                    return new Command(null, "/gc purge does not take chats: /gc chats archives+packs old chats, and "
                            + "/gc purge compacts journals/search-index (pass 'trash --delete-conversations' to permanently delete archives). Nothing was run.", false);
                }
                if (!targets.isEmpty()) targets.forEach(params.putArray("targets")::add);
                if (grace > 0) params.put("grace_days", grace);
                if (older > 0) params.put("older_than_days", older);
                if (sessionId != null && !sessionId.isEmpty()) params.put("session_id", sessionId);
                if (deleteConversations) params.put("allow_conversation_deletion", true);
                if (allProjects) params.put("all_projects", true);
                params.put("apply", explicitApply);
                return new Command(params, null, !explicitApply);
            }
            case "chats" -> {
                params.put("action", "run");
                boolean explicitApply = false;
                boolean explicitDryRun = false;
                long older = -1;
                for (int i = 1; i < parts.length; i++) {
                    String raw = parts[i];
                    String token = raw.toLowerCase(Locale.ROOT);
                    if (isApplyToken(token)) explicitApply = true;
                    else if (isDryRunTrueToken(token)) explicitDryRun = true;
                    else if (token.startsWith("--older-than=")) {
                        older = parseDays(raw.substring("--older-than=".length()));
                        if (older <= 0) return new Command(null, "Invalid --older-than value: " + raw + " (must be >= 1)", false);
                    } else if (token.equals("--older-than")) {
                        if (i + 1 >= parts.length) return new Command(null, "Missing value for --older-than", false);
                        older = parseDays(parts[++i]);
                        if (older <= 0) return new Command(null, "Invalid --older-than value: " + parts[i] + " (must be >= 1)", false);
                    } else {
                        return new Command(null, "Unknown option for /gc chats: '" + raw + "'. Try /gc help.", false);
                    }
                }
                if (explicitApply && explicitDryRun) {
                    return new Command(null, "Cannot combine --yes/--apply with --dry-run=true.", false);
                }
                params.putArray("targets").add("chats");
                if (older > 0) params.put("older_than_days", older);
                params.put("apply", explicitApply);
                return new Command(params, null, !explicitApply);
            }
            case "compress", "drafts" -> {
                params.put("action", "run");
                params.putArray("targets").add(sub);
                boolean explicitApply = false;
                boolean explicitDryRun = false;
                boolean allProjects = false;
                for (int i = 1; i < parts.length; i++) {
                    String raw = parts[i];
                    String token = raw.toLowerCase(Locale.ROOT);
                    if (isApplyToken(token)) explicitApply = true;
                    else if (isDryRunTrueToken(token)) explicitDryRun = true;
                    else if (token.equals("--all-projects")) allProjects = true;
                    else return new Command(null, "Unknown option for /gc " + sub + ": '" + raw + "'. Try /gc help.", false);
                }
                if (explicitApply && explicitDryRun) {
                    return new Command(null, "Cannot combine --yes/--apply with --dry-run=true.", false);
                }
                if (allProjects) params.put("all_projects", true);
                params.put("apply", explicitApply);
                return new Command(params, null, !explicitApply);
            }
            case "memory" -> {
                params.put("action", "run");
                params.putArray("targets").add("memory");
                boolean explicitApply = false;
                boolean explicitDryRun = false;
                for (int i = 1; i < parts.length; i++) {
                    String raw = parts[i];
                    String token = raw.toLowerCase(Locale.ROOT);
                    if (isApplyToken(token)) explicitApply = true;
                    else if (isDryRunTrueToken(token)) explicitDryRun = true;
                    else return new Command(null, "Unknown option for /gc memory: '" + raw + "'. Try /gc help.", false);
                }
                if (explicitApply && explicitDryRun) {
                    return new Command(null, "Cannot combine --yes/--apply with --dry-run=true.", false);
                }
                params.put("apply", explicitApply);
                return new Command(params, null, false);
            }
            case "pin", "unpin", "restore" -> {
                String sessionId = null;
                for (int i = 1; i < parts.length; i++) {
                    String raw = parts[i];
                    String lower = raw.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("--session=")) sessionId = raw.substring("--session=".length()).trim();
                    else if (lower.equals("--session") && i + 1 < parts.length) sessionId = parts[++i].trim();
                    else if (!raw.startsWith("-") && sessionId == null) sessionId = raw.trim();
                    else return new Command(null, "Usage: /gc " + sub + " <session-id>", false);
                }
                if (sessionId == null || sessionId.isEmpty()) {
                    return new Command(null, "Usage: /gc " + sub + " <session-id>", false);
                }
                params.put("action", sub);
                params.put("session_id", sessionId);
                return new Command(params, null, false);
            }
            default -> {
                if (isIrreversiblePurgeTarget(sub)) {
                    return new Command(null, "'" + sub + "' is a purge target, not a subcommand. Use: /gc purge " + sub
                            + ("trash".equals(sub) ? " --delete-conversations --yes" : " [--yes]"), false);
                }
                if (isKnownTarget(sub)) {
                    return new Command(null, "'" + sub + "' is a gc target, not a subcommand. Use: /gc run " + sub + " [--yes]", false);
                }
                return new Command(null, "Unknown /gc subcommand '" + sub + "'. Try /gc help.", false);
            }
        }
    }

    private static Command parseBareFlags(String[] parts) {
        boolean explicitApply = false;
        boolean explicitDryRun = false;
        boolean allProjects = false;
        long older = -1;
        String sessionId = null;
        for (int i = 0; i < parts.length; i++) {
            String raw = parts[i];
            String token = raw.toLowerCase(Locale.ROOT);
            if (token.equals("--help") || token.equals("-h")) {
                return new Command(null, COMMAND_HELP, false);
            } else if (isApplyToken(token)) {
                explicitApply = true;
            } else if (isDryRunTrueToken(token)) {
                explicitDryRun = true;
            } else if (token.equals("--all-projects")) {
                allProjects = true;
            } else if (token.startsWith("--older-than=")) {
                older = parseDays(raw.substring("--older-than=".length()));
                if (older <= 0) return new Command(null, "Invalid --older-than value: " + raw + " (must be >= 1)", false);
            } else if (token.equals("--older-than")) {
                if (i + 1 >= parts.length) return new Command(null, "Missing value for --older-than", false);
                older = parseDays(parts[++i]);
                if (older <= 0) return new Command(null, "Invalid --older-than value: " + parts[i] + " (must be >= 1)", false);
            } else if (token.startsWith("--session=")) {
                sessionId = raw.substring("--session=".length()).trim();
                if (sessionId.isEmpty()) return new Command(null, "Missing value for --session", false);
            } else if (token.equals("--session")) {
                if (i + 1 >= parts.length) return new Command(null, "Missing value for --session", false);
                sessionId = parts[++i].trim();
            } else {
                return new Command(null, "Unknown option '" + raw + "'. Try /gc help.", false);
            }
        }
        if (explicitApply && explicitDryRun) {
            return new Command(null, "Cannot combine --yes/--apply with --dry-run=true.", false);
        }
        ObjectNode params = new ObjectMapper().createObjectNode();
        if (explicitApply) {
            params.put("action", "run");
            params.put("apply", true);
        } else {
            params.put("action", "report");
        }
        if (allProjects) params.put("all_projects", true);
        if (older > 0) params.put("older_than_days", older);
        if (sessionId != null && !sessionId.isEmpty()) params.put("session_id", sessionId);
        return new Command(params, null, false);
    }

    private static boolean isApplyToken(String token) {
        return token.equals("--yes") || token.equals("-y")
                || token.equals("--apply") || token.equals("apply")
                || token.equals("--dry-run=false");
    }

    private static boolean isDryRunTrueToken(String token) {
        return token.equals("--dry-run") || token.equals("--dry-run=true");
    }

    private static long parseDays(String raw) {
        try { return Long.parseLong(raw.strip()); } catch (NumberFormatException e) { return -1; }
    }

    @Override public String id() { return "gc"; }

    @Override
    public String description() {
        return "Garbage-collect the Kompile home. Actions: report (dry run, always safe), run "
                + "(clean default targets: chats, logs, temp, session-tmp, process-output, aux-state, compress, native-libs), "
                + "purge (compact journals/search-index by default; never permanently deletes conversations unless "
                + "targets=['trash'] AND allow_conversation_deletion=true are both explicitly passed), restore <sessionId> "
                + "(restores and auto-pins), pin/unpin <sessionId>. session-tmp cleans "
                + "per-session scratch dirs (conversations/<id>/tmp) written by the /tmp write-ban "
                + "redirect: pass session_id to empty one session's scratch now, otherwise scratch "
                + "idle past sessionTmpMaxIdleDays is swept (the current session is protected). "
                + "Opt-in run targets: cache, external-caches, search-index, memory, drafts. Without apply=true, run/purge is a "
                + "dry run that only reports. The report lists every known project's .kompile store; run/purge "
                + "clean only the current project's .kompile unless all_projects=true.";
    }

    @Override
    public String compactHint() {
        return "gc action=report|run|purge|restore|pin|unpin [targets=...] [apply=true] — "
                + "report is the safe default; conversations are compressed, never deleted unless allow_conversation_deletion=true";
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
        addArrayProp(props, "targets", "Target ids to include in run/purge. Default run targets: chats, logs, temp, "
                + "session-tmp, process-output, aux-state, compress, native-libs. Opt-in run targets: cache, "
                + "external-caches, search-index, memory, drafts. Purge targets: journals, search-index, trash. "
                + "Omitted = default targets for the action.");
        addBooleanProp(props, "apply", "Required true for run/purge to change anything; false = dry run (default)");
        addBooleanProp(props, "all_projects", "Also clean every known project's .kompile (logs, process-output, "
                + "aux-state, compress, cache, drafts), not just the current project's (default false)");
        addBooleanProp(props, "allow_conversation_deletion",
                "Explicitly allow irreversible deletion of archived conversations when targeting trash (default false; without it, conversations are only compressed)");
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
                case "report" -> report(context, params, kompileHome, workingDirectory);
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

    /** Outcome of executing run/purge across both core GcService targets and extra targets. */
    public record ExecutionOutcome(String rendered, boolean hasFailures, List<String> targets) {}

    // ------------------------------------------------------------------ actions

    private ToolResult report(ToolContext context, JsonNode params, Path kompileHome, Path workingDirectory)
            throws IOException {
        GcOptions options = options(context, kompileHome, workingDirectory, params);
        GcReport gcReport = GcService.withDefaultTargets().report(options)
                .withAdditionalResults(List.of(
                        runSearchIndexGc(kompileHome, true, List.of()),
                        runMemoryGc(workingDirectory, true, false),
                        runDraftsGc(options.projectRoots(), true)));
        return ToolResult.success("gc report (dry run)",
                gcReport.render() + "Run '/gc --yes' (or 'kompile gc --yes') to clean default targets.\n");
    }

    private ToolResult runOrPurge(ToolContext context, JsonNode params, Path kompileHome, Path workingDirectory,
                                  boolean purge) throws IOException {
        boolean apply = params.path("apply").asBoolean(false);
        List<String> targetIds = stringList(params.path("targets"));
        GcOptions options = options(context, kompileHome, workingDirectory, params);

        ExecutionOutcome outcome = executeRunOrPurge(kompileHome, workingDirectory, options, targetIds, purge, apply);
        StringBuilder text = new StringBuilder(outcome.rendered());
        if (!apply) text.append("Pass apply=true (or --yes) to actually clean.\n");
        return ToolResult.success((purge ? "gc purge" : "gc run") + (apply ? "" : " (dry run)"),
                text.toString(), Map.of("targets", outcome.targets()));
    }

    /**
     * Shared executor for {@code GcTool} and standalone {@code kompile gc}.
     *
     * <ul>
     *   <li>{@code purge=false} ({@code run}): rejects irreversible purge targets ({@code trash},
     *       {@code journals}); omitting {@code targets} runs only {@code GcService} default targets.</li>
     *   <li>{@code purge=true} ({@code purge}): omitting {@code targets} defaults to
     *       {@code [journals, search-index]}. Targeting {@code trash} with {@code apply=true}
     *       refuses permanent deletion unless {@link GcOptions#isAllowConversationDeletion()} is true.</li>
     *   <li>Extra targets ({@code search-index}, {@code memory}, {@code drafts}) are filtered out
     *       before invoking {@link GcService#run}, so naming them alone never throws.</li>
     * </ul>
     */
    public static ExecutionOutcome executeRunOrPurge(Path kompileHome, Path workingDirectory, GcOptions options,
                                                     List<String> requestedTargets, boolean purge, boolean apply)
            throws IOException {
        GcService service = GcService.withDefaultTargets();
        List<String> effective;
        if (requestedTargets == null || requestedTargets.isEmpty()) {
            effective = purge ? DEFAULT_PURGE_TARGETS : null;
        } else {
            validateTargets(service, requestedTargets, purge);
            effective = requestedTargets;
        }

        if (apply && effective != null && effective.contains("trash") && !options.isAllowConversationDeletion()) {
            throw new IllegalArgumentException(
                    "Refusing to permanently delete archived conversations without --delete-conversations "
                            + "(allow_conversation_deletion=true). Conversations are preserved by default; "
                            + "use 'compress --yes' to losslessly compress archives.");
        }

        List<String> serviceTargets = null;
        List<String> extraTargets = new ArrayList<>();
        if (effective != null) {
            serviceTargets = new ArrayList<>();
            for (String id : effective) {
                if (EXTRA_TARGETS.contains(id)) extraTargets.add(id);
                else serviceTargets.add(id);
            }
        }

        List<GcResult> allResults = new ArrayList<>();
        if (serviceTargets == null || !serviceTargets.isEmpty()) {
            GcReport gcReport = service.run(serviceTargets, options, !apply);
            allResults.addAll(gcReport.results());
        }
        if (extraTargets.contains("search-index")) {
            allResults.add(runSearchIndexGc(kompileHome, !apply,
                    purge ? List.of("purge drops retired rows and atomically rebuilds a compact projection")
                          : List.of()));
        }
        if (extraTargets.contains("memory")) {
            allResults.add(runMemoryGc(workingDirectory, !apply, apply));
        }
        if (extraTargets.contains("drafts")) {
            allResults.add(runDraftsGc(options.projectRoots(), !apply));
        }

        GcReport combined = new GcReport(!apply, allResults);
        List<String> allIds = new ArrayList<>(service.targets().stream().map(t -> t.id()).toList());
        allIds.addAll(EXTRA_TARGETS);
        return new ExecutionOutcome(combined.render(), combined.hasFailures(), allIds);
    }

    private static void validateTargets(GcService service, List<String> targetIds, boolean purge) {
        List<String> validIds = new ArrayList<>(service.targets().stream().map(t -> t.id()).toList());
        validIds.addAll(EXTRA_TARGETS.stream().sorted().toList());
        for (String id : targetIds) {
            if (!purge && IRREVERSIBLE_PURGE_TARGETS.contains(id)) {
                throw new IllegalArgumentException("Target '" + id
                        + "' is irreversible and requires action=purge (not action=run).");
            }
            if (EXTRA_TARGETS.contains(id)) continue;
            service.target(id).orElseThrow(() -> new IllegalArgumentException(
                    "Unknown gc target: " + id + ". Valid: " + String.join(", ", validIds)));
        }
    }

    private ToolResult restore(JsonNode params, Path kompileHome) throws IOException {
        String id = params.path("session_id").asText("").trim();
        if (id.isEmpty()) return ToolResult.error("session_id is required for restore");
        Path conversations = kompileHome.resolve("conversations");
        ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention.restore(conversations.toFile(), id);
        return ToolResult.success("gc restore",
                "Restored and pinned session " + id + " from trash (excluded from future archival until unpinned).");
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
        GcOptions.GcOptionsBuilder builder = config.toOptions(kompileHome, workingDirectory).toBuilder()
                .chatMaxAgeDays(params != null && params.hasNonNull("older_than_days")
                        ? params.path("older_than_days").asLong() : config.chatMaxAgeDays)
                .trashGraceDays(params != null && params.hasNonNull("grace_days")
                        ? Math.max(1, params.path("grace_days").asLong()) : config.trashGraceDays)
                .allowConversationDeletion(params != null && params.path("allow_conversation_deletion").asBoolean(false))
                .explicitSessionTmpId(explicitSession.isEmpty() ? null : explicitSession)
                .currentSessionId(context.getSessionId());
        if (params != null && params.path("all_projects").asBoolean(false)) {
            builder.projectDirectories(KnownProjects.roots(kompileHome, workingDirectory));
        }
        return builder.build();
    }

    /**
     * search-index: projection rows and dead SQLite pages of {@code .search-index.db}.
     * On apply, builds a fresh compact DB into a private staging file (leaving the live DB readable
     * throughout) and atomically swaps it into place on success so concurrent MCP/CLI readers are
     * never locked out.
     */
    public static GcResult runSearchIndexGc(Path kompileHome, boolean dryRun, List<String> notes) throws IOException {
        Path conversations = kompileHome.resolve("conversations");
        Path database = conversations.resolve(SEARCH_INDEX);
        long before = Files.isRegularFile(database) ? Files.size(database) : 0;
        List<String> allNotes = new ArrayList<>(notes);
        if (before == 0) {
            allNotes.add("no search index present; it is rebuilt from conversation sources on demand");
            return new GcResult("search-index", dryRun, 0, 0, 0, allNotes, List.of());
        }
        if (dryRun) {
            allNotes.add("rebuildable SQLite projection; apply compacts into a fresh staging DB and swaps atomically");
            return new GcResult("search-index", true, before, 0, 0, allNotes, List.of());
        }
        String suffix = ".gc-rebuild-" + java.util.UUID.randomUUID();
        Path staging = conversations.resolve(SEARCH_INDEX + suffix);
        Path stagingJournal = conversations.resolve(SEARCH_INDEX + suffix + "-journal");
        try {
            new ConversationSearchIndex(conversations).rebuildCompactInto(staging);
            Files.deleteIfExists(stagingJournal);
            try {
                Files.move(staging, database,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(staging, database, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.deleteIfExists(conversations.resolve(SEARCH_INDEX + "-journal"));
            long after = Files.isRegularFile(database) ? Files.size(database) : 0;
            long reclaimed = Math.max(0L, before - after);
            allNotes.add("rebuilt compact projection: " + GcReport.formatBytes(before)
                    + " -> " + GcReport.formatBytes(after));
            return new GcResult("search-index", false, before, reclaimed, 1, allNotes, List.of());
        } catch (Exception failure) {
            return new GcResult("search-index", false, before, 0, 0, allNotes,
                    List.of("rebuild skipped: " + failure.getMessage()));
        } finally {
            try { Files.deleteIfExists(staging); } catch (IOException ignored) { /* best effort */ }
            try { Files.deleteIfExists(stagingJournal); } catch (IOException ignored) { /* best effort */ }
        }
    }

    /**
     * memory: dedupe plan per scope via {@link MemoryCompactor}. A dry run reports the
     * plan; a real run applies it (the compactor keeps its own backup first).
     */
    public static GcResult runMemoryGc(Path workingDirectory, boolean dryRun, boolean apply)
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

    /**
     * drafts across several projects (the current one, or every known one with --all-projects):
     * one combined result, each note prefixed with its project when there is more than one.
     */
    public static GcResult runDraftsGc(List<Path> projectRoots, boolean dryRun) throws IOException {
        if (projectRoots == null || projectRoots.isEmpty()) return runDraftsGc((Path) null, dryRun);
        if (projectRoots.size() == 1) return runDraftsGc(projectRoots.get(0), dryRun);
        long scanned = 0;
        long reclaimed = 0;
        int items = 0;
        List<String> notes = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        int empty = 0;
        for (Path root : projectRoots) {
            GcResult result = runDraftsGc(root, dryRun);
            scanned += result.scannedBytes();
            reclaimed += result.reclaimedBytes();
            items += result.items();
            if (result.scannedBytes() == 0 && result.failures().isEmpty()) {
                empty++;
                continue;
            }
            result.notes().forEach(note -> notes.add(root + ": " + note));
            result.failures().forEach(failure -> failures.add(root + ": " + failure));
        }
        if (empty > 0) notes.add("no drafts.git store in " + empty + " of " + projectRoots.size() + " projects");
        return new GcResult("drafts", dryRun, scanned, reclaimed, items, notes, failures);
    }

    /** drafts: JGit repack/gc on {@code <project>/.kompile/drafts.git}. */
    public static GcResult runDraftsGc(Path workingDirectory, boolean dryRun) throws IOException {
        if (workingDirectory == null) {
            return new GcResult("drafts", dryRun, 0, 0, 0, List.of("no project directory"), List.of());
        }
        Path draftsGit = workingDirectory.toAbsolutePath().normalize().resolve(".kompile").resolve("drafts.git");
        long before = dirSize(draftsGit);
        if (before == 0) {
            return new GcResult("drafts", dryRun, 0, 0, 0, List.of("no drafts.git store present"), List.of());
        }
        if (dryRun) {
            return new GcResult("drafts", true, before, 0, 0,
                    List.of("repacks loose JGit objects in .kompile/drafts.git on apply"), List.of());
        }
        try (var store = ai.kompile.cli.main.chat.drafts.DraftStore.open(workingDirectory)) {
            long reclaimed = store.gc();
            return new GcResult("drafts", false, before, reclaimed, 1,
                    List.of("repacked .kompile/drafts.git, reclaimed " + GcReport.formatBytes(reclaimed)),
                    List.of());
        } catch (Exception failure) {
            return new GcResult("drafts", false, before, 0, 0, List.of(),
                    List.of("drafts gc failed: " + failure.getMessage()));
        }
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

    public static String renderExtraResults(List<GcResult> results) {
        StringBuilder text = new StringBuilder();
        for (GcResult result : results) {
            String reclaimLabel = result.dryRun() ? "would reclaim" : "reclaimed";
            text.append(String.format(Locale.ROOT, "%-15s scanned %10s   %s %10s   items %d%n",
                    result.targetId(), GcReport.formatBytes(result.scannedBytes()),
                    reclaimLabel, GcReport.formatBytes(result.reclaimedBytes()), result.items()));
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
