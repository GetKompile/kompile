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
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.drafts.DraftDiffIndexFeed;
import ai.kompile.cli.main.chat.drafts.DraftStore;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyEntry;
import ai.kompile.cli.main.chat.drafts.DraftStore.ApplyRecord;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftAuthor;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftException;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftFile;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftRevision;
import ai.kompile.cli.main.chat.drafts.DraftStore.DraftSummary;
import ai.kompile.cli.main.chat.drafts.DraftStore.FileChange;
import ai.kompile.cli.main.chat.drafts.DraftStore.RebaseResult;
import ai.kompile.cli.main.chat.drafts.DraftStore.Workspace;
import ai.kompile.cli.main.codeindex.BackgroundIndexService;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.CoordinationStateManager.AgentEditGuard;
import ai.kompile.project.KompileProjectStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Version-controlled drafts and audited applies.
 *
 * <p>Agents that are not ready to change the project — waiting for a build window, handing work to
 * a reviewer, or running as read-and-draft workers — record the change here instead of copying
 * files into private overlay directories or writing hunks into markdown. Every revision is a JGit
 * commit tied to the session, agent and model; {@code apply} writes a revision into the project all
 * or nothing after checking the files still match the draft's base and that no other agent holds
 * an edit lock on them; {@code revert} undoes an apply only while the files are exactly as applied.
 * Revisions, applies and reverts are recorded in the diff index.</p>
 */
public class DraftTool implements CliTool {

    private static final int MAX_DIFF_CHARS = 60_000;
    private static final Set<String> MUTATING = Set.of("create", "revise", "rebase", "apply", "revert", "discard",
            "supersede");

    private final CoordinationStateManager coordinationManager;

    public DraftTool() {
        this(null);
    }

    public DraftTool(CoordinationStateManager coordinationManager) {
        this.coordinationManager = coordinationManager;
    }

    @Override
    public String id() { return "draft"; }

    @Override
    public String description() {
        return "Version-controlled drafts of project edits (JGit, per project under .kompile/drafts.git), tied to "
                + "your session, agent and model. Use this INSTEAD of copying files into overlay/backup directories, "
                + "writing hunks into markdown, or keeping sha256 manifests and save scripts — those are blocked. "
                + "Actions: create (title + files/edits/patches), revise (draft_id + more changes or drop_paths), "
                + "show (diff of a revision vs its base), log (revision history), list (drafts and status), "
                + "rebase (three-way merge onto the current project files), apply (write a revision into the "
                + "project: all or nothing, refuses drifted files and files another agent has locked), revert "
                + "(undo an apply while the files are unchanged since), discard, supersede (draft_id + "
                + "supersede_with: close a draft because a revision of another draft now carries its change — "
                + "drafts are based on the live files, so they cannot be stacked on an unapplied draft; fold "
                + "the change into the other draft's next revision and supersede this one), audit "
                + "(apply/revert trail). "
                + "Edits use the same rules as edit/edit_patch. Revisions, applies and reverts appear in diff_index.";
    }

    @Override
    public String compactHint() {
        return "JGit drafts tied to session/agent/model — NEVER overlay dirs or *-draft.md. create/revise/show/log/"
                + "list/rebase/apply/revert/discard/supersede/audit; apply is atomic + audited, rebase is a 3-way "
                + "merge; drafts can't stack on an unapplied draft — fold the change into the other draft and "
                + "supersede the old one.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "create, revise, show, log, list, rebase, apply, revert, discard, supersede, "
                + "or audit");
        ArrayNode actions = action.putArray("enum");
        for (String name : List.of("create", "revise", "show", "log", "list", "rebase", "apply", "revert",
                "discard", "supersede", "audit")) {
            actions.add(name);
        }
        stringProp(props, "draft_id", "Draft id (revise, show, log, rebase, apply, discard, supersede)");
        stringProp(props, "supersede_with", "supersede: the id of the draft whose revision now carries this "
                + "draft's change (drafts cannot be stacked on an unapplied draft; fold the change into that "
                + "draft's next revision, then supersede this one with it)");
        stringProp(props, "title", "create: what the draft changes");
        stringProp(props, "note", "Revision/apply note: why this revision exists");
        stringProp(props, "model", "Your model id. Recorded with every revision/apply; required unless your "
                + "agent configuration already names it");
        stringProp(props, "revision", "show/apply: revision commit id (default: the draft head)");
        stringProp(props, "expected_revision", "revise: refuse if the draft head is no longer this commit");
        stringProp(props, "apply_id", "revert: the apply to undo");
        stringProp(props, "status", "list: open (default: open, applied, reverted), all, or one status");
        stringProp(props, "session_id", "list/audit: only drafts last touched by this session");

        ObjectNode files = props.putObject("files");
        files.put("type", "array");
        files.put("description", "create/revise: whole-file content [{file_path, content}] (new files)");
        ObjectNode fileItem = files.putObject("items");
        fileItem.put("type", "object");
        fileItem.putObject("properties").putObject("file_path").put("type", "string");
        ((ObjectNode) fileItem.get("properties")).putObject("content").put("type", "string");
        fileItem.putArray("required").add("file_path").add("content");

        ObjectNode edits = props.putObject("edits");
        edits.put("type", "array");
        edits.put("description", "create/revise: exact replacements [{file_path, old_string, new_string, "
                + "replace_all?}] applied to the draft's current content of the file (the project file the first time)");
        ObjectNode editItem = edits.putObject("items");
        editItem.put("type", "object");
        ObjectNode editProps = editItem.putObject("properties");
        editProps.putObject("file_path").put("type", "string");
        editProps.putObject("old_string").put("type", "string");
        editProps.putObject("new_string").put("type", "string");
        editProps.putObject("replace_all").put("type", "boolean");
        editItem.putArray("required").add("file_path").add("old_string").add("new_string");

        ObjectNode patches = props.putObject("patches");
        patches.put("type", "array");
        patches.put("description", "create/revise: per-file hunks [{file_path, patch}] located by content, "
                + "as in edit_patch");
        ObjectNode patchItem = patches.putObject("items");
        patchItem.put("type", "object");
        ObjectNode patchProps = patchItem.putObject("properties");
        patchProps.putObject("file_path").put("type", "string");
        patchProps.putObject("patch").put("type", "string");
        patchItem.putArray("required").add("file_path").add("patch");

        ObjectNode drop = props.putObject("drop_paths");
        drop.put("type", "array");
        drop.put("description", "revise: files to remove from the draft");
        drop.putObject("items").put("type", "string");

        EditCoordinatorTool.addEditAgentNameProperty(props);
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() { return "draft"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        context.checkPermission(permissionKey(), "Draft: " + action);
        Path projectRoot = projectRoot(context.getWorkingDirectory());
        DraftAuthor author = null;
        if (MUTATING.contains(action)) {
            author = author(params, context);
            if (author == null) {
                return ToolResult.error("model is required: pass model=<the model id you are running as>. "
                        + "Drafts record the model that produced every revision and apply.");
            }
        }
        try (DraftStore store = DraftStore.open(projectRoot)) {
            DraftDiffIndexFeed feed = new DraftDiffIndexFeed(projectRoot);
            return switch (action) {
                case "create" -> create(params, context, store, feed, author);
                case "revise" -> revise(params, context, store, feed, author);
                case "show" -> show(params, store);
                case "log" -> log(params, store);
                case "list" -> list(params, store);
                case "rebase" -> rebase(params, store, feed, author);
                case "apply" -> apply(params, context, store, feed, author);
                case "revert" -> revert(params, context, store, feed, author);
                case "discard" -> discard(params, store, author);
                case "supersede" -> supersede(params, store, author);
                case "audit" -> audit(params, store);
                default -> ToolResult.error("Unknown action '" + action + "'. Use create, revise, show, log, list, "
                        + "rebase, apply, revert, discard, supersede, or audit.");
            };
        } catch (DraftException e) {
            return ToolResult.error(e.getMessage());
        } catch (IOException e) {
            return ToolResult.error("Draft store error in " + projectRoot.resolve(DraftStore.REPO_DIR) + ": "
                    + e.getMessage());
        }
    }

    // ── Actions ──────────────────────────────────────────────────────────────

    private ToolResult create(JsonNode params, ToolContext context, DraftStore store, DraftDiffIndexFeed feed,
                              DraftAuthor author) throws IOException, DraftException, ToolExecutionException {
        Map<String, String> work = computeWork(params, context, store, null);
        DraftRevision revision = store.create(params.path("title").asText(""), author, work,
                store.projectWorkspace());
        String indexNote = index(() -> feed.recordRevision(revision, null));
        return ToolResult.success("draft " + revision.draftId(),
                describeRevision("Created", revision, null) + indexNote,
                Map.of("draft_id", revision.draftId(), "revision", revision.revision(),
                        "commit", revision.commitId()));
    }

    private ToolResult revise(JsonNode params, ToolContext context, DraftStore store, DraftDiffIndexFeed feed,
                              DraftAuthor author) throws IOException, DraftException, ToolExecutionException {
        String draftId = required(params, "draft_id");
        DraftRevision previous = store.head(draftId);
        Map<String, String> work = computeWork(params, context, store, previous);
        List<String> drop = new ArrayList<>();
        for (JsonNode path : params.path("drop_paths")) {
            drop.add(store.relativize(context.resolvePath(path.asText(""))));
        }
        if (work.isEmpty() && drop.isEmpty()) {
            throw new DraftException("revise needs files, edits, patches or drop_paths.");
        }
        DraftRevision revision = store.revise(draftId, text(params, "expected_revision"), text(params, "note"),
                author, work, drop, store.projectWorkspace());
        String indexNote = index(() -> feed.recordRevision(revision, previous));
        return ToolResult.success("draft " + draftId,
                describeRevision("Revised", revision, previous) + indexNote,
                Map.of("draft_id", draftId, "revision", revision.revision(), "commit", revision.commitId()));
    }

    private ToolResult show(JsonNode params, DraftStore store) throws IOException, DraftException {
        String draftId = required(params, "draft_id");
        String commit = text(params, "revision");
        DraftRevision revision = commit == null ? store.head(draftId) : store.revision(draftId, commit);
        StringBuilder out = new StringBuilder(header(revision, store.status(draftId)));
        StringBuilder diffs = new StringBuilder();
        for (DraftFile file : revision.files()) {
            diffs.append(DraftStore.unifiedDiff(file.path(), file.base(), file.work())).append('\n');
        }
        out.append('\n').append(truncate(diffs.toString()));
        return ToolResult.success("draft " + draftId, out.toString(),
                Map.of("draft_id", draftId, "revision", revision.revision(), "commit", revision.commitId()));
    }

    private ToolResult log(JsonNode params, DraftStore store) throws IOException, DraftException {
        String draftId = required(params, "draft_id");
        StringBuilder out = new StringBuilder("Draft " + draftId + " (" + store.status(draftId) + ")\n");
        for (DraftRevision revision : store.log(draftId)) {
            out.append("  r").append(revision.revision()).append(' ').append(DraftStore.shortId(revision.commitId()))
                    .append("  ").append(revision.time()).append("  ").append(revision.author().agent())
                    .append(" / ").append(revision.author().model())
                    .append(" (").append(revision.author().modelSource()).append(")  session ")
                    .append(revision.author().sessionId());
            if (!DraftStore.STATUS_OPEN.equals(revision.status())) out.append("  [").append(revision.status()).append(']');
            if (revision.supersededBy() != null) out.append(" by ").append(revision.supersededBy());
            out.append('\n');
            if (revision.note() != null) out.append("      ").append(revision.note().replace("\n", "\n      ")).append('\n');
            out.append("      files: ").append(String.join(", ",
                    revision.files().stream().map(DraftFile::path).toList())).append('\n');
        }
        return ToolResult.success("draft log " + draftId, out.toString());
    }

    private ToolResult list(JsonNode params, DraftStore store) throws IOException, DraftException {
        String status = Optional.ofNullable(text(params, "status")).orElse("open").toLowerCase(Locale.ROOT);
        String session = text(params, "session_id");
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (DraftSummary draft : store.list()) {
            boolean statusMatch = switch (status) {
                case "all" -> true;
                // The default list is the apply list: closed drafts are not pending work.
                case "open" -> !DraftStore.STATUS_DISCARDED.equals(draft.status())
                        && !DraftStore.STATUS_SUPERSEDED.equals(draft.status());
                default -> status.equals(draft.status());
            };
            if (!statusMatch) continue;
            if (session != null && !session.equals(draft.lastAuthor().sessionId())) continue;
            shown++;
            out.append(draft.draftId()).append("  [").append(draft.status()).append("]  r").append(draft.revision())
                    .append(' ').append(DraftStore.shortId(draft.headCommit())).append("  ").append(draft.title())
                    .append("\n    ").append(draft.updated()).append("  ").append(draft.lastAuthor().agent())
                    .append(" / ").append(draft.lastAuthor().model()).append("  session ")
                    .append(draft.lastAuthor().sessionId())
                    .append("\n    files: ").append(String.join(", ", draft.paths()));
            if (draft.lastApplyId() != null) out.append("\n    last apply: ").append(draft.lastApplyId());
            if (DraftStore.STATUS_SUPERSEDED.equals(draft.status())) {
                String by = draft.supersededBy();
                if (by != null) out.append("\n    superseded by: ").append(by);
            }
            out.append('\n');
        }
        if (shown == 0) out.append("No drafts match (status=").append(status).append(").");
        return ToolResult.success("drafts", out.toString(), Map.of("count", shown));
    }

    private ToolResult rebase(JsonNode params, DraftStore store, DraftDiffIndexFeed feed, DraftAuthor author)
            throws IOException, DraftException {
        String draftId = required(params, "draft_id");
        DraftRevision previous = store.head(draftId);
        RebaseResult result = store.rebase(draftId, text(params, "note"), author, store.projectWorkspace());
        if (result.hasConflicts()) {
            StringBuilder out = new StringBuilder("Rebase of " + draftId + " has conflicts; nothing was committed.\n"
                    + "Resolve by revising the draft against the current project files, then rebase again.\n");
            result.conflicts().forEach((path, text) ->
                    out.append("\n=== ").append(path).append(" ===\n").append(truncate(text)));
            return ToolResult.error(out.toString());
        }
        DraftRevision revision = result.revision();
        if (result.mergedPaths().isEmpty()) {
            return ToolResult.success("draft " + draftId, "Draft " + draftId + " is already based on the current "
                    + "project files (revision " + revision.revision() + ").");
        }
        String indexNote = index(() -> feed.recordRevision(revision, previous));
        return ToolResult.success("draft " + draftId,
                describeRevision("Rebased", revision, previous) + "Merged: " + String.join(", ", result.mergedPaths())
                        + "\n" + indexNote,
                Map.of("draft_id", draftId, "revision", revision.revision(), "commit", revision.commitId()));
    }

    private ToolResult apply(JsonNode params, ToolContext context, DraftStore store, DraftDiffIndexFeed feed,
                             DraftAuthor author) throws IOException, DraftException, ToolExecutionException {
        String draftId = required(params, "draft_id");
        String commit = text(params, "revision");
        DraftRevision revision = commit == null ? store.head(draftId) : store.revision(draftId, commit);
        List<Path> targets = new ArrayList<>();
        for (DraftFile file : revision.files()) {
            targets.add(context.resolveMutationPath(store.resolve(file.path()).toString()));
        }
        context.checkPermission("edit", "Apply draft " + draftId + " revision " + revision.revision()
                + " (" + targets.size() + " file(s))");
        String refused = lockRefusal(params, context, targets);
        if (refused != null) return ToolResult.error(refused);

        ApplyRecord record = store.apply(draftId, revision.commitId(), author, trackedWorkspace(store, context));
        notifyCodeIndexAfterApply(store, record);
        String indexNote = index(() -> feed.recordApply(record, false));
        StringBuilder out = new StringBuilder("Applied " + draftId + " revision " + record.revision() + " as "
                + record.applyId() + " (" + DraftStore.shortId(record.commitId()) + ")\n");
        for (FileChange change : record.changes()) {
            out.append("  ").append(change.before() == null ? "created " : "updated ").append(change.path()).append('\n');
        }
        out.append("Undo with draft action=revert apply_id=").append(record.applyId()).append('\n').append(indexNote);
        return ToolResult.success("draft apply " + draftId, out.toString(),
                Map.of("draft_id", draftId, "apply_id", record.applyId(), "commit", record.commitId(),
                        "files", record.changes().size()));
    }

    private ToolResult revert(JsonNode params, ToolContext context, DraftStore store, DraftDiffIndexFeed feed,
                              DraftAuthor author) throws IOException, DraftException, ToolExecutionException {
        String applyId = required(params, "apply_id");
        ApplyRecord applied = store.readApply(applyId);
        List<Path> targets = new ArrayList<>();
        for (FileChange change : applied.changes()) {
            targets.add(context.resolveMutationPath(store.resolve(change.path()).toString()));
        }
        context.checkPermission("edit", "Revert " + applyId + " (" + targets.size() + " file(s))");
        String refused = lockRefusal(params, context, targets);
        if (refused != null) return ToolResult.error(refused);

        ApplyRecord record = store.revert(applyId, text(params, "note"), author, trackedWorkspace(store, context));
        notifyCodeIndexAfterApply(store, record);
        String indexNote = index(() -> feed.recordApply(record, true));
        StringBuilder out = new StringBuilder("Reverted " + applyId + " (" + DraftStore.shortId(record.revertCommit())
                + ")\n");
        for (FileChange change : record.changes()) {
            out.append("  ").append(change.before() == null ? "deleted " : "restored ").append(change.path()).append('\n');
        }
        out.append(indexNote);
        return ToolResult.success("draft revert " + applyId, out.toString(),
                Map.of("apply_id", applyId, "commit", record.revertCommit()));
    }

    private ToolResult discard(JsonNode params, DraftStore store, DraftAuthor author)
            throws IOException, DraftException {
        String draftId = required(params, "draft_id");
        DraftRevision revision = store.discard(draftId, text(params, "note"), author);
        return ToolResult.success("draft " + draftId, "Discarded " + draftId + " at revision "
                + revision.revision() + "; its history stays in " + DraftStore.REPO_DIR + ".");
    }

    private ToolResult supersede(JsonNode params, DraftStore store, DraftAuthor author)
            throws IOException, DraftException {
        String draftId = required(params, "draft_id");
        String replacement = required(params, "supersede_with");
        DraftRevision revision = store.supersede(draftId, replacement, text(params, "note"), author);
        DraftRevision target = store.head(replacement);
        return ToolResult.success("draft " + draftId, "Superseded " + draftId + " at revision " + revision.revision()
                + " (" + DraftStore.shortId(revision.commitId()) + ") by " + replacement + " (r" + target.revision()
                + " " + DraftStore.shortId(target.commitId()) + ", " + store.status(replacement) + ")\n"
                + "It no longer applies and is hidden from the default list; its history stays in "
                + DraftStore.REPO_DIR + ". Apply " + replacement + " when the project is ready.",
                Map.of("draft_id", draftId, "revision", revision.revision(), "commit", revision.commitId(),
                        "superseded_by", replacement));
    }

    private ToolResult audit(JsonNode params, DraftStore store) throws IOException, DraftException {
        String draftId = text(params, "draft_id");
        String session = text(params, "session_id");
        StringBuilder out = new StringBuilder();
        int shown = 0;
        // Paths only: the audit never shows file content, so no before/after blob is inflated.
        for (ApplyEntry record : store.applyEntries(draftId)) {
            if (session != null && !session.equals(record.author().sessionId())
                    && (record.revertedBy() == null || !session.equals(record.revertedBy().sessionId()))) continue;
            shown++;
            out.append(record.applyId()).append("  [").append(record.status()).append("]  ")
                    .append(record.draftId()).append(" r").append(record.revision()).append(' ')
                    .append(DraftStore.shortId(record.draftCommit()))
                    .append("\n    applied ").append(record.time()).append(" by ").append(describe(record.author()));
            if (record.revertedBy() != null) {
                out.append("\n    reverted ").append(DraftStore.shortId(record.revertCommit())).append(" by ")
                        .append(describe(record.revertedBy()));
            }
            out.append("\n    files: ").append(String.join(", ", record.paths())).append('\n');
        }
        if (shown == 0) out.append("No applies recorded").append(draftId == null ? "." : " for " + draftId + ".");
        return ToolResult.success("draft audit", out.toString(), Map.of("count", shown));
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * New content per project-relative path: whole files first, then exact edits, then hunks, each
     * applied to the draft's current content of the file (the live project file the first time).
     */
    private static Map<String, String> computeWork(JsonNode params, ToolContext context, DraftStore store,
                                                   DraftRevision current)
            throws IOException, DraftException, ToolExecutionException {
        Map<String, String> work = new LinkedHashMap<>();
        Workspace live = store.projectWorkspace();
        for (JsonNode file : params.path("files")) {
            String path = pathOf(file, context, store);
            if (!file.has("content")) throw new DraftException("files entry for " + path + " needs content.");
            work.put(path, file.path("content").asText(""));
        }
        for (JsonNode edit : params.path("edits")) {
            String path = pathOf(edit, context, store);
            String content = currentContent(path, work, current, live);
            try {
                work.put(path, EditEngine.apply(content, edit.path("old_string").asText(""),
                        edit.path("new_string").asText(""), edit.path("replace_all").asBoolean(false)).newContent());
            } catch (EditEngine.NoMatchException e) {
                throw new DraftException(path + ": " + e.getMessage());
            }
        }
        for (JsonNode patch : params.path("patches")) {
            String path = pathOf(patch, context, store);
            String content = currentContent(path, work, current, live);
            try {
                work.put(path, ApplyPatchFormat.applyHunks(path, content,
                        ApplyPatchFormat.parseHunksBody(patch.path("patch").asText(""))));
            } catch (ApplyPatchFormat.FormatException e) {
                throw new DraftException(path + ": " + e.getMessage());
            }
        }
        return work;
    }

    private static String currentContent(String path, Map<String, String> work, DraftRevision current,
                                         Workspace live) throws IOException, DraftException {
        if (work.containsKey(path)) return work.get(path);
        if (current != null) {
            Optional<DraftFile> drafted = current.file(path);
            if (drafted.isPresent()) return drafted.get().work();
        }
        return live.read(path).orElseThrow(() -> new DraftException(path
                + " does not exist in the project; add it with files=[{file_path, content}]."));
    }

    private static String pathOf(JsonNode entry, ToolContext context, DraftStore store)
            throws DraftException, ToolExecutionException {
        String raw = entry.path("file_path").asText("");
        if (raw.isBlank()) throw new DraftException("Every files/edits/patches entry needs file_path.");
        return store.relativize(context.resolvePath(raw));
    }

    /** Edit-lock arbitration over every file the apply/revert may write, before anything is written. */
    private String lockRefusal(JsonNode params, ToolContext context, List<Path> targets) {
        CoordinationStateManager coordinator = coordinationManager != null
                ? coordinationManager : context.getCoordinator();
        AgentEditGuard guard = EditCoordinatorTool.guardEdit(coordinator,
                EditCoordinatorTool.lockOwner(params, context), targets);
        if (guard == null) return null;
        if (guard.isBusy()) return guard.busyMessage();
        List<String> conflicts = new ArrayList<>();
        for (Path target : targets) {
            String message = guard.conflictMessage(target.toAbsolutePath().toString());
            if (message != null) conflicts.add(message);
        }
        return conflicts.isEmpty() ? null : "Nothing written:\n" + String.join("\n", conflicts);
    }

    /** Project workspace that keeps the session's read snapshots current during atomic apply/revert. */
    private static Workspace trackedWorkspace(DraftStore store, ToolContext context) {
        Workspace project = store.projectWorkspace();
        return new Workspace() {
            @Override
            public Optional<String> read(String path) throws IOException {
                return project.read(path);
            }

            @Override
            public void write(String path, String content) throws IOException {
                project.write(path, content);
                context.recordFileRead(store.resolve(path));
            }

            @Override
            public void delete(String path) throws IOException {
                project.delete(path);
            }
        };
    }

    /** Notify background code indexing once per committed apply/revert with all touched paths. */
    private static void notifyCodeIndexAfterApply(DraftStore store, ApplyRecord record) {
        if (record == null || record.changes().isEmpty()) return;
        List<Path> touched = new ArrayList<>(record.changes().size());
        for (FileChange change : record.changes()) {
            touched.add(store.resolve(change.path()));
        }
        BackgroundIndexService.getInstance().noteFilesWritten(touched);
    }

    /**
     * The author of a mutating call. The model comes from the tool context's agent configuration, else
     * the caller's own {@code model} parameter; null when neither names one.
     */
    static DraftAuthor author(JsonNode params, ToolContext context) {
        AgentConfig agentConfig = context.getAgent();
        String model;
        String source;
        String declared = params.path("model").asText("").strip();
        if (agentConfig != null && agentConfig.getModelOverride() != null
                && !agentConfig.getModelOverride().isBlank()) {
            model = agentConfig.getModelOverride();
            source = "agent-config";
        } else if (!declared.isEmpty()) {
            model = declared;
            source = "self-reported";
        } else {
            return null;
        }
        String agent = EditCoordinatorTool.lockOwner(params, context);
        if (agent == null && agentConfig != null) agent = agentConfig.getName();
        return new DraftAuthor(context.getSessionId(), agent, model, source);
    }

    /** Project root: the kompile project, else the enclosing git work tree, else the working directory. */
    public static Path projectRoot(Path workingDirectory) {
        Path working = (workingDirectory == null ? Path.of(".") : workingDirectory).toAbsolutePath().normalize();
        Optional<Path> project = new KompileProjectStore().findProjectRoot(working);
        if (project.isPresent()) return project.get();
        for (Path dir = working; dir != null; dir = dir.getParent()) {
            if (Files.exists(dir.resolve(".git"))) return dir;
        }
        return working;
    }

    private interface IndexWrite {
        int run() throws IOException;
    }

    /** Diff-index recording never undoes a committed draft operation, but a failure is reported. */
    private static String index(IndexWrite write) {
        try {
            write.run();
            return "";
        } catch (IOException | RuntimeException e) {
            return "\nWarning: not recorded in the diff index: " + e.getMessage();
        }
    }

    private static String describeRevision(String verb, DraftRevision revision, DraftRevision previous) {
        StringBuilder out = new StringBuilder(verb + " draft " + revision.draftId() + " revision "
                + revision.revision() + " (" + DraftStore.shortId(revision.commitId()) + ") by "
                + describe(revision.author()) + "\n");
        for (DraftFile file : revision.files()) {
            String before = previous == null ? file.base()
                    : previous.file(file.path()).map(DraftFile::work).orElse(file.base());
            if (before != null && before.equals(file.work())) continue;
            String diff = DraftStore.unifiedDiff(file.path(), before, file.work());
            long added = diff.lines().filter(l -> l.startsWith("+") && !l.startsWith("+++")).count();
            long removed = diff.lines().filter(l -> l.startsWith("-") && !l.startsWith("---")).count();
            out.append("  ").append(file.isNew() ? "new " : "").append(file.path())
                    .append(" +").append(added).append(" -").append(removed).append('\n');
        }
        out.append("Show it with draft action=show draft_id=").append(revision.draftId())
                .append("; apply with action=apply when the project is ready.\n");
        return out.toString();
    }

    private static String header(DraftRevision revision, String status) {
        StringBuilder out = new StringBuilder("Draft ").append(revision.draftId()).append(" [").append(status)
                .append("] r").append(revision.revision()).append(' ').append(DraftStore.shortId(revision.commitId()))
                .append("\nTitle: ").append(revision.title())
                .append("\nBy: ").append(describe(revision.author())).append(" at ").append(revision.time());
        if (revision.note() != null) out.append("\nNote: ").append(revision.note());
        if (revision.supersededBy() != null) {
            out.append("\nSuperseded by: ").append(revision.supersededBy()).append(" — this draft no longer applies.");
        }
        return out.append('\n').toString();
    }

    private static String describe(DraftAuthor author) {
        return author.agent() + " / " + author.model() + " (" + author.modelSource() + "), session "
                + author.sessionId();
    }

    private static String truncate(String text) {
        return text.length() <= MAX_DIFF_CHARS ? text
                : text.substring(0, MAX_DIFF_CHARS) + "\n... (" + (text.length() - MAX_DIFF_CHARS)
                + " more characters; show one revision or fewer files)";
    }

    private static String required(JsonNode params, String field) throws DraftException {
        String value = text(params, field);
        if (value == null) throw new DraftException(field + " is required.");
        return value;
    }

    private static String text(JsonNode params, String field) {
        String value = params.path(field).asText("").strip();
        return value.isEmpty() ? null : value;
    }

    private static void stringProp(ObjectNode props, String name, String description) {
        props.putObject(name).put("type", "string").put("description", description);
    }
}
