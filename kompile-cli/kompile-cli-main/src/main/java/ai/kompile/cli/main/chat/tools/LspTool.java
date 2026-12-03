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
import ai.kompile.cli.main.codeindex.IndexDatabase;
import ai.kompile.cli.main.codeindex.LocalCodeIndexer;
import ai.kompile.cli.main.codeindex.LocalCodeKGraphPublisher;
import ai.kompile.cli.main.codeindex.CodeIndexDiagnostics;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.lsp.LspException;
import ai.kompile.cli.main.lsp.LspServerConfig;
import ai.kompile.cli.main.lsp.LspServerConnection;
import ai.kompile.cli.main.lsp.LspServerManager;
import ai.kompile.cli.main.lsp.LspServerRegistry;
import ai.kompile.cli.main.lsp.WorkspaceEditApplier;
import ai.kompile.cli.main.lsp.check.LspCheckRunner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.eclipse.lsp4j.CallHierarchyItem;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.MarkedString;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.SymbolKind;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbol;
import org.eclipse.lsp4j.WorkspaceSymbolLocation;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.Map;

/**
 * MCP tool exposing language-server operations over the {@link LspServerManager}:
 * go-to-definition, find-references, hover, document/workspace symbols, rename
 * (WorkspaceEdit, dry-run by default), diagnostics, and server lifecycle control.
 *
 * <p>Addressing is either explicit {@code file_path} + {@code line}/{@code column}
 * (1-based, converted to LSP's 0-based positions at the boundary) or a {@code symbol}
 * resolved through the local code index.</p>
 */
public class LspTool implements CliTool {

    private final CoordinationStateManager coordinator;
    private final LspServerManager manager;

    public LspTool() {
        this(null);
    }

    public LspTool(CoordinationStateManager coordinator) {
        this.coordinator = coordinator;
        this.manager = LspServerManager.getInstance();
    }

    @Override
    public String id() {
        return "lsp";
    }

    @Override
    public String permissionKey() {
        return "lsp";
    }

    @Override
    public McpToolAnnotations mcpAnnotations() {
        return McpToolAnnotations.WRITE;
    }

    @Override
    public String compactHint() {
        return "Language-server ops: action=definition|references|call_hierarchy|hover|symbols|workspace_symbols|rename|diagnostics|check|servers."
                + " Address by file_path+line+column (1-based) or symbol; call_hierarchy requires explicit position,"
                + " direction=incoming|outgoing, max_depth=1, max_results<=100. rename is dry_run by default."
                + " check: fail-closed verdict for file_paths=[...] (backend=[...] per compile database, overlay=<dir>).";
    }

    @Override
    public String description() {
        return """
                Analyze and refactor code through external language servers (no grep needed).

                Actions:
                  definition        — go to a symbol's definition
                  references        — find all references to a symbol
                  call_hierarchy    — opt-in one-hop static incoming/outgoing calls (explicit file_path+line+column)
                  hover             — type/signature/doc at a position
                  symbols           — document symbol outline for a file
                  workspace_symbols — search symbols across a project (needs query + file_path or language)
                  rename            — rename a symbol project-wide via a WorkspaceEdit (dry_run by default)
                  diagnostics       — compile/lint problems for a file (says so when the server never answered)
                  check             — fail-closed check of every touched file (the edit-verification gate)
                  servers           — list | status | start | stop | restart

                check (file_paths=[...]):
                  Each file gets a verdict per context: PASS | FAIL | NOT_CHECKED | NOT_APPLICABLE. OVERALL PASS needs
                  every file to have >=1 PASS and no FAIL/NOT_CHECKED; a file nothing checked FAILS. NOT_CHECKED
                  reasons (TIMEOUT, CHANGED_DURING_CHECK, NO_SERVER, SERVER_ERROR, BUSY) prove nothing either way.
                  C/C++/CUDA: one clangd per compile database, from <project>/.kompile/lsp-check.json
                  {"compileDatabases":{name:path}, "defaultBackends":[...]} or compile_commands.json at the root/build.
                  backend=[...] makes those databases and a verdict on each mandatory; compile_db=["NAME=PATH"] adds one.
                  Contexts: EXACT (own compile row), INCLUDER (header checked through TUs that directly include it,
                  max_dependents of them, 0=all), INFERRED (header no TU includes, or a new source not yet in the
                  database: interpolated command, provisional), PROJECT (other languages' project server).
                  nvcc rows are rewritten to clang CUDA flags: clang's CUDA frontend, not nvcc device codegen.
                  overlay=<dir> sends <dir>/<rel> as unsaved buffers for <overlay_root>/<rel> (default root: project),
                  so staged edits are checked without touching the tree. Syntax/semantic check only: no build
                  inclusion, link or runtime proof. timeout_ms per check (default 180000), settle_ms (1500), jobs.

                Addressing (for definition/references/hover/rename):
                  - explicit: file_path + line + column   (line/column are 1-based)
                  - or:       symbol (+ optional project_id, resolved via the local code index)

                call_hierarchy requires advertised server support and explicit declaration addressing, not symbol lookup.
                direction=incoming (default) or outgoing; max_depth=1 only; max_results=20 (1–100), also caps
                call-site ranges per edge. timeout_ms=10000 (1–30000) bounds prepare+calls after document sync,
                additionally limited by the server's configured request timeout; startup/lock wait are separate.
                Ambiguous prepared declarations return choices, not a guessed overload. Ranges use LSP zero-based
                UTF-16 coordinates with exclusive ends. fromRanges belong to the caller (incoming: from; outgoing: target).
                Static analysis is server-dependent, not exact runtime dispatch or a completeness guarantee.
                No graph persistence. LSP cannot cap remote computation/response size; cancellation is best-effort.
                rename never writes unless dry_run=false; a dry run renders a diff preview.
                Languages (first installed command wins): java, kotlin, scala, groovy, clojure, c/c++/cuda/objc
                (clangd|ccls), rust, go, zig, swift, fortran, c#, f#, python (pyright|basedpyright|pylsp|jedi),
                ruby, php, lua, perl, r, julia, bash, powershell, haskell, ocaml, elixir, erlang, gleam, elm,
                dart, typescript/javascript, vue, svelte, astro, html, css/scss/less, graphql, json, yaml, toml,
                xml, markdown, latex, sql, dockerfile, terraform, nix, cmake, protobuf. `servers list` shows which
                are installed; a missing binary yields an install hint. First jdtls start is slow (indexing).""";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "Which operation to run.");
        ArrayNode actionEnum = action.putArray("enum");
        for (String a : List.of("definition", "references", "call_hierarchy", "hover", "symbols",
                "workspace_symbols", "rename", "diagnostics", "check", "servers")) {
            actionEnum.add(a);
        }

        strProp(props, "file_path", "Target file (relative to the working directory).");
        intProp(props, "line", "1-based line of the target position.");
        intProp(props, "column", "1-based column of the target position.");
        strProp(props, "symbol", "Symbol name/FQN to address via the local code index (alternative to file_path).");
        strProp(props, "project_id", "Local code-index project id for symbol addressing (default: \"default\").");
        strProp(props, "new_name", "New identifier for a rename.");
        boolProp(props, "dry_run", "For rename: preview only without writing (default: true).");
        strProp(props, "query", "Query string for workspace_symbols.");

        ObjectNode serverAction = props.putObject("server_action");
        serverAction.put("type", "string");
        serverAction.put("description", "For action=servers: list | status | start | stop | restart.");
        ArrayNode saEnum = serverAction.putArray("enum");
        for (String a : List.of("list", "status", "start", "stop", "restart")) {
            saEnum.add(a);
        }

        strProp(props, "language", "Language key for workspace_symbols / server start|stop|restart (e.g. java, go).");
        intProp(props, "timeout_ms", "call_hierarchy protocol budget: 1–30000 ms (default 10000); excludes startup/sync/lock wait."
                + " check: per-file budget for the server's answer (default 180000). Advisory for other actions.");
        stringListProp(props, "file_paths", "check: every file to verify (relative to the working directory).");
        stringListProp(props, "backend", "check: required compile-database names (each must exist and give a verdict per file).");
        stringListProp(props, "compile_db", "check: extra compile databases as NAME=PATH (build dir or compile_commands.json).");
        strProp(props, "overlay", "check: directory of staged files sent as unsaved buffers instead of the tree's bytes.");
        strProp(props, "overlay_root", "check: tree directory the overlay's relative paths map onto (default: project root).");
        intProp(props, "settle_ms", "check: quiet period after the last diagnostics publish before a result is final (default 1500).");
        intProp(props, "max_dependents", "check: includer translation units per header and database (default 3, 0 = all).");
        intProp(props, "jobs", "check: concurrent file checks (default: half the CPUs, at most 8).");
        ObjectNode direction = props.putObject("direction");
        direction.put("type", "string");
        direction.put("description", "For call_hierarchy: incoming (default) or outgoing.");
        direction.putArray("enum").add("incoming").add("outgoing");
        intProp(props, "max_results", "call_hierarchy: declarations/edges and ranges per edge, 1–100 (default 20); no remote response-size limit.");
        ((ObjectNode) props.get("max_results")).put("minimum", 1).put("maximum", 100);
        intProp(props, "max_depth", "call_hierarchy: only one-hop static calls are supported (must be 1).");
        ((ObjectNode) props.get("max_depth")).put("minimum", 1).put("maximum", 1);
        intProp(props, "diag_wait_ms", "How long to wait for diagnostics to publish (default: 3000).");
        intProp(props, "max_tokens", "Truncate output to this token budget (0 = unlimited).");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "LSP operation");
        String action = text(params, "action");
        if (action.isEmpty()) {
            return ToolResult.error("action is required "
                    + "(definition|references|call_hierarchy|hover|symbols|workspace_symbols|rename|diagnostics|check|servers)");
        }
        manager.setWorkingDirectory(context.getWorkingDirectory());
        int maxTokens = params.path("max_tokens").asInt(0);
        try {
            ToolResult result = switch (action) {
                case "definition" -> doDefinition(params, context);
                case "references" -> doReferences(params, context);
                case "call_hierarchy" -> doCallHierarchy(params, context);
                case "hover" -> doHover(params, context);
                case "symbols" -> doSymbols(params, context);
                case "workspace_symbols" -> doWorkspaceSymbols(params, context);
                case "rename" -> doRename(params, context);
                case "diagnostics" -> doDiagnostics(params, context);
                case "check" -> doCheck(params, context);
                case "servers" -> doServers(params, context);
                default -> ToolResult.error("unknown action: " + action);
            };
            return truncate(result, maxTokens);
        } catch (ToolExecutionException e) {
            throw e;
        } catch (IllegalStateException e) {
            // missing server binary — message carries the install hint
            return ToolResult.error(e.getMessage());
        } catch (LspException e) {
            return ToolResult.error("LSP error: " + e.getMessage());
        } catch (Exception e) {
            return ToolResult.error("LSP " + action + " failed: " + e.getMessage());
        }
    }

    // ── Actions ──────────────────────────────────────────────────────────────

    private ToolResult doDefinition(JsonNode params, ToolContext context) throws Exception {
        Target target = resolveTarget(params, context);
        requirePosition(target, "definition");
        LspServerConnection conn = manager.getOrStart(target.file());
        Either<List<? extends Location>, List<? extends LocationLink>> result =
                conn.definition(target.file(), target.position());
        return renderLocations("Definition", flattenDefinition(result), context);
    }

    private ToolResult doReferences(JsonNode params, ToolContext context) throws Exception {
        Target target = resolveTarget(params, context);
        requirePosition(target, "references");
        LspServerConnection conn = manager.getOrStart(target.file());
        List<? extends Location> refs = conn.references(target.file(), target.position(), true);
        List<Location> locs = refs == null ? List.of() : new ArrayList<>(refs);
        return renderLocations("References", locs, context);
    }

    private ToolResult doCallHierarchy(JsonNode params, ToolContext context) throws Exception {
        String direction = text(params, "direction");
        if (!params.has("direction")) direction = "incoming";
        if (!List.of("incoming", "outgoing").contains(direction)) {
            return ToolResult.error("direction must be incoming or outgoing");
        }
        int maxResults = boundedCallHierarchyInt(params, "max_results", 20, 1,
                LspServerConnection.MAX_CALL_HIERARCHY_RESULTS);
        int timeoutMs = boundedCallHierarchyInt(params, "timeout_ms", 10000, 1,
                (int) LspServerConnection.MAX_CALL_HIERARCHY_TIMEOUT_MS);
        boundedCallHierarchyInt(params, "max_depth", 1, 1, 1);
        if (text(params, "file_path").isEmpty() || !text(params, "symbol").isEmpty()) {
            return ToolResult.error("call_hierarchy requires explicit file_path, line and column;"
                    + " symbol/index heuristics are not used. Choose the exact declaration.");
        }
        boundedCallHierarchyInt(params, "line", 0, 1, Integer.MAX_VALUE);
        boundedCallHierarchyInt(params, "column", 0, 1, Integer.MAX_VALUE);
        Target target = resolveTarget(params, context);
        LspServerConnection conn = manager.getOrStart(target.file());
        return renderCallHierarchy(conn.callHierarchy(target.file(), target.position(), direction,
                maxResults, timeoutMs), direction);
    }

    private static int boundedCallHierarchyInt(JsonNode params, String key, int defaultValue, int min, int max) {
        JsonNode value = params.get(key);
        if (value != null && (!value.isIntegralNumber() || !value.canConvertToInt())) {
            throw new IllegalArgumentException(key + " must be an integer between " + min + " and " + max);
        }
        int number = value == null ? defaultValue : value.intValue();
        if (number < min || number > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
        return number;
    }

    private static ToolResult renderCallHierarchy(LspServerConnection.CallHierarchyResult result,
                                                   String direction) throws Exception {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("analysis", "language-server static call hierarchy; not exact runtime dispatch or guaranteed complete");
        output.put("direction", direction);
        output.put("maxDepth", 1);
        output.put("coordinates", "LSP: zero-based UTF-16, end-exclusive ranges");
        output.put("persisted", false);
        output.put("totalDeclarations", result.totalDeclarations());
        output.put("declarations", result.declarations().stream().map(LspTool::callDeclaration).toList());
        output.put("declarationsTruncated", result.totalDeclarations() > result.declarations().size());
        boolean ambiguous = result.totalDeclarations() > 1;
        output.put("status", ambiguous ? "ambiguous" : result.totalDeclarations() == 0 ? "no_declaration" : "ok");
        if (ambiguous) {
            output.put("message", "Ambiguous prepared declarations; no calls requested. Choose an exact declaration"
                    + " from the URI/selectionRange choices and retry with file_path and 1-based line/column.");
        } else if (result.totalDeclarations() == 0) {
            output.put("message", "No callable declaration prepared at this position; this does not prove there are no calls.");
        }
        List<Map<String, Object>> edges = new ArrayList<>();
        for (var edge : result.calls()) {
            CallHierarchyItem target = result.declarations().get(0);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("from", callDeclaration("incoming".equals(direction) ? edge.peer() : target));
            row.put("to", callDeclaration("incoming".equals(direction) ? target : edge.peer()));
            row.put("fromUri", "incoming".equals(direction) ? edge.peer().getUri() : target.getUri());
            row.put("fromRanges", edge.fromRanges().stream().map(LspTool::callRange).toList());
            row.put("totalRanges", edge.totalRanges());
            row.put("rangesTruncated", edge.totalRanges() > edge.fromRanges().size());
            edges.add(row);
        }
        output.put("calls", edges);
        output.put("totalCalls", result.totalCalls());
        output.put("callsTruncated", result.totalCalls() > result.calls().size());
        output.put("limits", "Client-retained results only; LSP has no remote result-size bound. Cancellation is best-effort.");
        return new ToolResult("Static call hierarchy", JsonUtils.standardMapper()
                .writerWithDefaultPrettyPrinter().writeValueAsString(output), output, ambiguous);
    }

    // Do not serialize server-private opaque data into the tool result; the connection round-trips it unchanged.
    private static Map<String, Object> callDeclaration(CallHierarchyItem item) {
        Map<String, Object> declaration = new LinkedHashMap<>();
        declaration.put("name", item.getName());
        declaration.put("kind", item.getKind() == null ? null : item.getKind().name());
        declaration.put("detail", item.getDetail());
        declaration.put("uri", item.getUri());
        declaration.put("range", callRange(item.getRange()));
        declaration.put("selectionRange", callRange(item.getSelectionRange()));
        return declaration;
    }

    private static Map<String, Object> callRange(Range range) {
        return Map.of("start", Map.of("line", range.getStart().getLine(), "character", range.getStart().getCharacter()),
                "end", Map.of("line", range.getEnd().getLine(), "character", range.getEnd().getCharacter()));
    }

    private ToolResult doHover(JsonNode params, ToolContext context) throws Exception {
        Target target = resolveTarget(params, context);
        requirePosition(target, "hover");
        LspServerConnection conn = manager.getOrStart(target.file());
        Hover hover = conn.hover(target.file(), target.position());
        String text = renderHover(hover);
        return ToolResult.success("Hover", text.isEmpty() ? "No hover information." : text);
    }

    private ToolResult doSymbols(JsonNode params, ToolContext context) throws Exception {
        Path file = resolveFileOnly(params, context);
        LspServerConnection conn = manager.getOrStart(file);
        List<Either<SymbolInformation, DocumentSymbol>> symbols = conn.documentSymbol(file);
        if (symbols == null || symbols.isEmpty()) {
            return ToolResult.success("Symbols", "No symbols found in " + rel(file, context));
        }
        StringBuilder sb = new StringBuilder();
        int[] count = {0};
        for (Either<SymbolInformation, DocumentSymbol> either : symbols) {
            if (either.isRight()) {
                renderDocumentSymbol(sb, either.getRight(), 0, count);
            } else if (either.getLeft() != null) {
                renderSymbolInformation(sb, either.getLeft());
                count[0]++;
            }
        }
        return ToolResult.success("Symbols (" + count[0] + ")", sb.toString().stripTrailing(),
                Map.of("count", count[0], "file", rel(file, context)));
    }

    private ToolResult doWorkspaceSymbols(JsonNode params, ToolContext context) throws Exception {
        String query = text(params, "query");
        if (query.isEmpty()) {
            return ToolResult.error("query is required for workspace_symbols");
        }
        LspServerConnection conn = resolveServer(params, context);
        Either<List<? extends SymbolInformation>, List<? extends WorkspaceSymbol>> result =
                conn.workspaceSymbol(query);
        StringBuilder sb = new StringBuilder();
        int count = 0;
        if (result != null && result.isLeft() && result.getLeft() != null) {
            for (SymbolInformation si : result.getLeft()) {
                sb.append(kindName(si.getKind())).append(' ').append(si.getName())
                        .append(" — ").append(locationLabel(si.getLocation(), context));
                appendContainer(sb, si.getContainerName());
                sb.append('\n');
                count++;
            }
        } else if (result != null && result.isRight() && result.getRight() != null) {
            for (WorkspaceSymbol ws : result.getRight()) {
                sb.append(kindName(ws.getKind())).append(' ').append(ws.getName())
                        .append(" — ").append(workspaceSymbolLabel(ws.getLocation(), context));
                appendContainer(sb, ws.getContainerName());
                sb.append('\n');
                count++;
            }
        }
        if (count == 0) {
            return ToolResult.success("Workspace symbols", "No symbols match: " + query);
        }
        return ToolResult.success("Workspace symbols (" + count + ")", sb.toString().stripTrailing(),
                Map.of("count", count, "query", query));
    }

    private ToolResult doRename(JsonNode params, ToolContext context) throws Exception {
        Target target = resolveTarget(params, context);
        requirePosition(target, "rename");
        String newName = text(params, "new_name");
        if (newName.isEmpty()) {
            return ToolResult.error("new_name is required for rename");
        }
        boolean dryRun = params.path("dry_run").asBoolean(true);
        LspServerConnection conn = manager.getOrStart(target.file());
        conn.prepareRename(target.file(), target.position());
        WorkspaceEdit edit = conn.rename(target.file(), target.position(), newName);
        if (isEmptyEdit(edit)) {
            return ToolResult.success("Rename",
                    "No rename edits produced — is the position on a renameable symbol?");
        }
        if (!dryRun) {
            context.checkPermission("edit", "LSP rename to '" + newName + "' in "
                    + rel(target.file(), context));
        }
        String projectId = projectIdFor(params, context);
        WorkspaceEditApplier applier = new WorkspaceEditApplier(context, coordinator);
        WorkspaceEditApplier.PostApplyHook hook = touched -> {
            conn.refreshFromDisk(touched);
            reindex(context.getWorkingDirectory(), projectId, touched);
        };
        WorkspaceEditApplier.Result result = applier.apply(edit, dryRun, hook);
        return ToolResult.success(dryRun ? "Rename (dry run)" : "Rename applied", result.output(),
                Map.of("dryRun", result.dryRun(), "applied", result.applied(),
                        "editCount", result.editCount(), "fileCount", result.fileCount(),
                        "created", result.created(), "renamed", result.renamed(), "deleted", result.deleted()));
    }

    private ToolResult doDiagnostics(JsonNode params, ToolContext context) throws Exception {
        Path file = resolveFileOnly(params, context);
        long waitMs = params.path("diag_wait_ms").asLong(3000);
        LspServerConnection conn = manager.getOrStart(file);
        LspServerConnection.DiagnosticsSnapshot snapshot = conn.collectDiagnostics(file, null, waitMs, 0);
        if (!snapshot.complete()) {
            return ToolResult.error("no diagnostics were published for " + rel(file, context) + " within " + waitMs
                    + "ms — that is NOT a clean result. Raise diag_wait_ms, or use action=check for a verdict.");
        }
        List<Diagnostic> diagnostics = new ArrayList<>(snapshot.diagnostics());
        if (diagnostics.isEmpty()) {
            return ToolResult.success("Diagnostics", "no diagnostics");
        }
        diagnostics.sort(Comparator.comparingInt(d -> d.getSeverity() != null ? d.getSeverity().getValue() : 99));
        String rel = rel(file, context);
        StringBuilder sb = new StringBuilder();
        for (Diagnostic d : diagnostics) {
            Position start = d.getRange().getStart();
            sb.append(severityName(d.getSeverity())).append(' ')
                    .append(rel).append(':').append(start.getLine() + 1).append(':').append(start.getCharacter() + 1);
            String tag = diagnosticTag(d);
            if (!tag.isEmpty()) {
                sb.append(" [").append(tag).append(']');
            }
            sb.append(' ').append(oneLine(d.getMessage())).append('\n');
        }
        return ToolResult.success("Diagnostics (" + diagnostics.size() + ")", sb.toString().stripTrailing(),
                Map.of("count", diagnostics.size(), "file", rel));
    }

    private ToolResult doCheck(JsonNode params, ToolContext context) throws Exception {
        Path wd = context.getWorkingDirectory();
        Map<String, Path> extra = new LinkedHashMap<>();
        for (String spec : stringList(params, "compile_db")) {
            int eq = spec.indexOf('=');
            if (eq <= 0 || eq == spec.length() - 1) {
                return ToolResult.error("compile_db entries are NAME=PATH, got: " + spec);
            }
            extra.put(spec.substring(0, eq).trim(), Path.of(spec.substring(eq + 1).trim()));
        }
        String overlay = text(params, "overlay");
        String overlayRoot = text(params, "overlay_root");
        LspCheckRunner.Request request = LspCheckRunner.Request.builder()
                .files(stringList(params, "file_paths").stream().map(Path::of).toList())
                .requiredBackends(stringList(params, "backend"))
                .extraDatabases(extra)
                .overlayDir(overlay.isEmpty() ? null : Path.of(overlay))
                .overlayRoot(overlayRoot.isEmpty() ? null : Path.of(overlayRoot))
                .timeoutMs(params.path("timeout_ms").asLong(0))
                .settleMs(params.has("settle_ms") ? params.path("settle_ms").asLong(-1) : -1)
                .maxDependents(params.has("max_dependents") ? params.path("max_dependents").asInt(3) : 3)
                .jobs(params.path("jobs").asInt(0))
                .workingDirectory(wd)
                .build();
        LspCheckRunner.Report report;
        try {
            report = LspCheckRunner.forManager(manager).run(request);
        } catch (IllegalArgumentException e) {
            return ToolResult.error("check: " + e.getMessage());
        }
        return renderCheck(report, context);
    }

    private ToolResult renderCheck(LspCheckRunner.Report report, ToolContext context) {
        StringBuilder sb = new StringBuilder();
        for (String note : report.notes()) {
            sb.append(note).append('\n');
        }
        int pass = 0;
        int fail = 0;
        int notChecked = 0;
        for (LspCheckRunner.Verdict v : report.verdicts()) {
            switch (v.status()) {
                case PASS -> pass++;
                case FAIL -> fail++;
                case NOT_CHECKED -> notChecked++;
                default -> { }
            }
            sb.append("VERDICT backend=").append(v.backend())
                    .append(" file=").append(rel(v.file(), context))
                    .append(" status=").append(v.status())
                    .append(" context=").append(v.context());
            if (v.via() != null) {
                sb.append(" via=").append(rel(v.via(), context));
            }
            if (!v.reason().isEmpty()) {
                sb.append(" reason=").append(v.reason());
            }
            if (v.status() == LspCheckRunner.Status.PASS || v.status() == LspCheckRunner.Status.FAIL) {
                sb.append(" errors=").append(v.errorCount()).append(" warnings=").append(v.warningCount());
            }
            if (v.overlay()) {
                sb.append(" overlay");
            }
            if (!v.detail().isEmpty()) {
                sb.append(" (").append(oneLine(v.detail())).append(')');
            }
            sb.append('\n');
            Path shown = v.via() != null ? v.via() : v.file();
            for (Diagnostic d : v.errors()) {
                Position start = d.getRange().getStart();
                sb.append("  error ").append(rel(shown, context)).append(':').append(start.getLine() + 1)
                        .append(':').append(start.getCharacter() + 1);
                String tag = diagnosticTag(d);
                if (!tag.isEmpty()) {
                    sb.append(" [").append(tag).append(']');
                }
                sb.append(' ').append(oneLine(d.getMessage())).append('\n');
            }
            if (v.errorCount() > v.errors().size()) {
                sb.append("  … ").append(v.errorCount() - v.errors().size()).append(" more error(s)\n");
            }
        }
        for (Map.Entry<Path, String> outcome : report.fileOutcomes().entrySet()) {
            sb.append("FILE ").append(rel(outcome.getKey(), context)).append(' ').append(outcome.getValue()).append('\n');
        }
        sb.append("OVERALL ").append(report.pass() ? "PASS" : "FAIL");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("overall", report.pass() ? "PASS" : "FAIL");
        meta.put("files", report.fileOutcomes().size());
        meta.put("pass", pass);
        meta.put("fail", fail);
        meta.put("notChecked", notChecked);
        String title = "check " + (report.pass() ? "PASS" : "FAIL") + " (" + report.fileOutcomes().size() + " file(s))";
        return new ToolResult(title, sb.toString(), meta, !report.pass());
    }

    private ToolResult doServers(JsonNode params, ToolContext context) throws Exception {
        String serverAction = text(params, "server_action");
        if (serverAction.isEmpty()) {
            serverAction = "list";
        }
        LspServerRegistry registry = manager.registry();
        return switch (serverAction) {
            case "list" -> renderServerList(registry);
            case "status" -> renderServerStatus();
            case "start", "stop", "restart" -> serverLifecycle(serverAction, params, context, registry);
            default -> ToolResult.error("unknown server_action: " + serverAction + " (list|status|start|stop|restart)");
        };
    }

    private ToolResult renderServerList(LspServerRegistry registry) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, LspServerConfig> entry : registry.servers().entrySet()) {
            LspServerConfig cfg = entry.getValue();
            Optional<List<String>> launch = registry.resolveCommand(cfg);
            boolean available = launch.isPresent();
            sb.append(available ? "✓ " : "✗ ").append(cfg.language());
            if (!cfg.enabled()) {
                sb.append(" (disabled)");
            }
            sb.append("  →  ").append(String.join(" ", launch.orElse(cfg.command()))).append('\n');
            if (!available && !cfg.alternatives().isEmpty()) {
                List<String> alts = new ArrayList<>();
                cfg.alternatives().forEach(a -> alts.add(String.join(" ", a)));
                sb.append("    or: ").append(String.join(" | ", alts)).append('\n');
            }
            List<String> matches = new ArrayList<>(new TreeSet<>(cfg.extensions()));
            matches.addAll(new TreeSet<>(cfg.filenames()));
            sb.append("    files: ").append(String.join(" ", matches)).append('\n');
            if (!available) {
                sb.append("    install: ").append(cfg.installHint()).append('\n');
            }
        }
        return ToolResult.success("Configured language servers", sb.toString().stripTrailing());
    }

    private ToolResult renderServerStatus() {
        List<LspServerManager.ServerStatus> statuses = manager.status();
        if (statuses.isEmpty()) {
            return ToolResult.success("Running servers", "no servers running");
        }
        StringBuilder sb = new StringBuilder();
        for (LspServerManager.ServerStatus s : statuses) {
            sb.append(s.language()).append("  [").append(s.state()).append("] pid=").append(s.pid())
                    .append(" up=").append(s.uptimeMs() / 1000).append("s docs=").append(s.openDocs())
                    .append(" diags=").append(s.diagnostics()).append('\n');
            sb.append("    root: ").append(s.root()).append('\n');
            if (!s.logFile().isEmpty()) {
                sb.append("    log:  ").append(s.logFile()).append('\n');
            }
            if (!s.lastError().isEmpty()) {
                sb.append("    error: ").append(s.lastError()).append('\n');
            }
        }
        return ToolResult.success("Running servers (" + statuses.size() + ")", sb.toString().stripTrailing());
    }

    private ToolResult serverLifecycle(String serverAction, JsonNode params, ToolContext context,
                                       LspServerRegistry registry) throws ToolExecutionException {
        String language = text(params, "language");
        if (language.isEmpty()) {
            return ToolResult.error("language is required for server_action=" + serverAction);
        }
        LspServerConfig cfg = registry.forLanguage(language);
        if (cfg == null) {
            return ToolResult.error("unknown language: " + language);
        }
        Path root = serverRoot(params, context, registry, cfg);
        switch (serverAction) {
            case "start" -> {
                LspServerConnection conn = manager.startServer(language, root);
                return ToolResult.success("Server started",
                        language + " started (pid " + conn.pid() + ") at " + conn.root());
            }
            case "stop" -> {
                boolean stopped = manager.stopServer(language, root);
                return ToolResult.success("Server stopped",
                        stopped ? (language + " stopped") : (language + " was not running at " + root));
            }
            case "restart" -> {
                LspServerConnection conn = manager.restartServer(language, root);
                return ToolResult.success("Server restarted",
                        language + " restarted (pid " + conn.pid() + ") at " + conn.root());
            }
            default -> {
                return ToolResult.error("unknown server_action: " + serverAction);
            }
        }
    }

    // ── Target resolution ────────────────────────────────────────────────────

    private record Target(Path file, Position position) {
    }

    private Target resolveTarget(JsonNode params, ToolContext context) throws ToolExecutionException {
        String filePath = text(params, "file_path");
        if (!filePath.isEmpty()) {
            Path file = context.resolvePath(filePath);
            if (!Files.exists(file)) {
                throw new ToolExecutionException("file not found: " + file);
            }
            Integer line = intOrNull(params, "line");
            Integer column = intOrNull(params, "column");
            Position pos = null;
            if (line != null) {
                int col = column != null ? column : 1;
                pos = new Position(Math.max(0, line - 1), Math.max(0, col - 1));
            }
            return new Target(file, pos);
        }
        String symbol = text(params, "symbol");
        if (!symbol.isEmpty()) {
            return resolveSymbol(symbol, text(params, "project_id"), context);
        }
        throw new ToolExecutionException("provide file_path (+ line/column) or symbol");
    }

    private Path resolveFileOnly(JsonNode params, ToolContext context) throws ToolExecutionException {
        String filePath = text(params, "file_path");
        if (!filePath.isEmpty()) {
            Path file = context.resolvePath(filePath);
            if (!Files.exists(file)) {
                throw new ToolExecutionException("file not found: " + file);
            }
            return file;
        }
        String symbol = text(params, "symbol");
        if (!symbol.isEmpty()) {
            return resolveSymbol(symbol, text(params, "project_id"), context).file();
        }
        throw new ToolExecutionException("provide file_path or symbol");
    }

    private Target resolveSymbol(String symbol, String projectId, ToolContext context) throws ToolExecutionException {
        String project = projectId.isEmpty() ? "default" : projectId;
        List<Map<String, Object>> rows;
        try (IndexDatabase index = LocalCodeIndexTool.openReader(project)) {
            if (index == null) {
                throw new ToolExecutionException("no local index for project " + project
                        + "; pass file_path/line/column or run local_code_index action='index'");
            }
            rows = index.search(symbol, null, 50);
        } catch (Exception e) {
            throw new ToolExecutionException("index search failed: " + e.getMessage());
        }
        Map<String, Object> best = pickBest(rows, symbol);
        if (best == null) {
            throw new ToolExecutionException("symbol not found in index: " + symbol);
        }
        String relPath = str(best, "filePath");
        if (relPath == null) {
            throw new ToolExecutionException("indexed symbol has no file path: " + symbol);
        }
        Path file = context.getWorkingDirectory().resolve(relPath).normalize();
        if (!Files.exists(file)) {
            Path alt = Path.of(relPath);
            if (Files.exists(alt)) {
                file = alt;
            }
        }
        Integer startLine = intVal(best, "startLine");
        int line0 = startLine != null ? Math.max(0, startLine - 1) : 0;
        int[] loc = locateOnLines(file, line0, simpleName(symbol));
        return new Target(file, new Position(loc[0], loc[1]));
    }

    private LspServerConnection resolveServer(JsonNode params, ToolContext context) throws ToolExecutionException {
        String filePath = text(params, "file_path");
        if (!filePath.isEmpty()) {
            Path file = context.resolvePath(filePath);
            return manager.getOrStart(file);
        }
        String language = text(params, "language");
        if (!language.isEmpty()) {
            LspServerRegistry registry = manager.registry();
            LspServerConfig cfg = registry.forLanguage(language);
            if (cfg == null) {
                throw new ToolExecutionException("unknown language: " + language);
            }
            Path wd = context.getWorkingDirectory();
            return manager.getOrStartByLanguage(language, registry.resolveRoot(wd, cfg, wd));
        }
        throw new ToolExecutionException("workspace_symbols requires file_path or language to select a server");
    }

    private Path serverRoot(JsonNode params, ToolContext context, LspServerRegistry registry, LspServerConfig cfg)
            throws ToolExecutionException {
        String filePath = text(params, "file_path");
        Path wd = context.getWorkingDirectory();
        if (!filePath.isEmpty()) {
            Path file = context.resolvePath(filePath);
            return registry.resolveRoot(file, cfg, wd);
        }
        return registry.resolveRoot(wd, cfg, wd);
    }

    // ── Rendering helpers ────────────────────────────────────────────────────

    private List<Location> flattenDefinition(Either<List<? extends Location>, List<? extends LocationLink>> result) {
        List<Location> out = new ArrayList<>();
        if (result == null) {
            return out;
        }
        if (result.isLeft() && result.getLeft() != null) {
            out.addAll(result.getLeft());
        } else if (result.isRight() && result.getRight() != null) {
            for (LocationLink link : result.getRight()) {
                Range range = link.getTargetSelectionRange() != null
                        ? link.getTargetSelectionRange() : link.getTargetRange();
                out.add(new Location(link.getTargetUri(), range));
            }
        }
        return out;
    }

    private ToolResult renderLocations(String title, List<Location> locations, ToolContext context) {
        if (locations.isEmpty()) {
            return ToolResult.success(title, "No results.");
        }
        Map<String, List<Location>> byUri = new LinkedHashMap<>();
        for (Location loc : locations) {
            byUri.computeIfAbsent(loc.getUri(), k -> new ArrayList<>()).add(loc);
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<String, List<Location>> entry : byUri.entrySet()) {
            Path file = uriToPath(entry.getKey());
            String rel = rel(file, context);
            for (Location loc : entry.getValue()) {
                Position start = loc.getRange().getStart();
                sb.append(rel).append(':').append(start.getLine() + 1).append(':').append(start.getCharacter() + 1);
                String lineText = lineText(file, start.getLine());
                if (!lineText.isBlank()) {
                    sb.append(" — ").append(lineText.trim());
                }
                sb.append('\n');
                count++;
            }
        }
        return ToolResult.success(title + " (" + count + ")", sb.toString().stripTrailing(),
                Map.of("count", count, "files", byUri.size()));
    }

    private String renderHover(Hover hover) {
        if (hover == null || hover.getContents() == null) {
            return "";
        }
        Either<List<Either<String, MarkedString>>, MarkupContent> contents = hover.getContents();
        if (contents.isRight() && contents.getRight() != null) {
            return nz(contents.getRight().getValue());
        }
        StringBuilder sb = new StringBuilder();
        if (contents.isLeft() && contents.getLeft() != null) {
            for (Either<String, MarkedString> item : contents.getLeft()) {
                if (item.isLeft()) {
                    sb.append(item.getLeft());
                } else if (item.getRight() != null) {
                    sb.append(item.getRight().getValue());
                }
                sb.append('\n');
            }
        }
        return sb.toString().strip();
    }

    private void renderDocumentSymbol(StringBuilder sb, DocumentSymbol symbol, int depth, int[] count) {
        sb.append("  ".repeat(depth)).append(kindName(symbol.getKind())).append(' ').append(symbol.getName());
        Range range = symbol.getRange();
        if (range != null) {
            sb.append("  [").append(range.getStart().getLine() + 1).append('-')
                    .append(range.getEnd().getLine() + 1).append(']');
        }
        sb.append('\n');
        count[0]++;
        if (symbol.getChildren() != null) {
            for (DocumentSymbol child : symbol.getChildren()) {
                renderDocumentSymbol(sb, child, depth + 1, count);
            }
        }
    }

    private void renderSymbolInformation(StringBuilder sb, SymbolInformation symbol) {
        sb.append(kindName(symbol.getKind())).append(' ').append(symbol.getName());
        if (symbol.getLocation() != null && symbol.getLocation().getRange() != null) {
            sb.append("  [").append(symbol.getLocation().getRange().getStart().getLine() + 1).append(']');
        }
        appendContainer(sb, symbol.getContainerName());
        sb.append('\n');
    }

    private String locationLabel(Location location, ToolContext context) {
        if (location == null) {
            return "?";
        }
        Path file = uriToPath(location.getUri());
        int line = location.getRange() != null ? location.getRange().getStart().getLine() + 1 : 1;
        return rel(file, context) + ":" + line;
    }

    private String workspaceSymbolLabel(Either<Location, WorkspaceSymbolLocation> location, ToolContext context) {
        if (location == null) {
            return "?";
        }
        if (location.isLeft()) {
            return locationLabel(location.getLeft(), context);
        }
        WorkspaceSymbolLocation wsl = location.getRight();
        return wsl != null ? rel(uriToPath(wsl.getUri()), context) : "?";
    }

    void reindex(Path workingDirectory, String projectId) {
        reindex(workingDirectory, projectId, List.of());
    }

    void reindex(Path workingDirectory, String projectId, java.util.Collection<Path> touched) {
        ai.kompile.cli.main.codeindex.BackgroundIndexService bg =
                ai.kompile.cli.main.codeindex.BackgroundIndexService.getInstance();
        if (bg.enabled() && touched != null && !touched.isEmpty()) {
            bg.noteFilesWritten(touched);
            return;
        }
        try (PrintStream sink = new PrintStream(OutputStream.nullOutputStream())) {
            LocalCodeIndexer indexer = new LocalCodeIndexer();
            // Refresh only an existing index, within the root and scope it records:
            // a rename never re-roots or re-scopes the index.
            Map<String, Object> stats = indexer.getStats(projectId);
            Object rootPath = stats.get("rootPath");
            Path root = rootPath == null || rootPath.toString().isBlank()
                    ? workingDirectory : Path.of(rootPath.toString());
            if (touched != null && !touched.isEmpty()) {
                indexer.indexChangedFiles(root, projectId, touched, sink);
            } else {
                indexer.refreshRecordedScope(root, projectId, sink);
            }
            if (bg.autoProjectEnabled()) {
                LocalCodeKGraphPublisher.publish(root, projectId, null, null);
            }
        } catch (Exception e) {
            CodeIndexDiagnostics.alert(
                    "[LSP] incremental reindex after rename failed: " + e.getMessage());
        }
    }

    // ── Small utilities ──────────────────────────────────────────────────────

    private void requirePosition(Target target, String action) throws ToolExecutionException {
        if (target.position() == null) {
            throw new ToolExecutionException(action + " requires line/column (with file_path) or a symbol");
        }
    }

    private static boolean isEmptyEdit(WorkspaceEdit edit) {
        if (edit == null) {
            return true;
        }
        boolean noChanges = edit.getChanges() == null || edit.getChanges().isEmpty();
        boolean noDocChanges = edit.getDocumentChanges() == null || edit.getDocumentChanges().isEmpty();
        return noChanges && noDocChanges;
    }

    private Map<String, Object> pickBest(List<Map<String, Object>> rows, String symbol) {
        Map<String, Object> nameMatch = null;
        for (Map<String, Object> row : rows) {
            if (symbol.equals(str(row, "fullyQualifiedName"))) {
                return row;
            }
            if (nameMatch == null && symbol.equals(str(row, "name"))) {
                nameMatch = row;
            }
        }
        if (nameMatch != null) {
            return nameMatch;
        }
        String simple = simpleName(symbol);
        for (Map<String, Object> row : rows) {
            if (simple.equals(str(row, "name"))) {
                return row;
            }
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int[] locateOnLines(Path file, int line0, String needle) {
        try {
            List<String> lines = Files.readAllLines(file);
            for (int delta = 0; delta <= 3; delta++) {
                for (int idx : new int[]{line0 + delta, line0 - delta}) {
                    if (idx < 0 || idx >= lines.size()) {
                        continue;
                    }
                    int col = lines.get(idx).indexOf(needle);
                    if (col >= 0) {
                        return new int[]{idx, col};
                    }
                }
            }
        } catch (Exception ignore) {
            // fall through to the indexed line, column 0
        }
        return new int[]{line0, 0};
    }

    private String lineText(Path file, int line0) {
        try {
            List<String> lines = Files.readAllLines(file);
            if (line0 >= 0 && line0 < lines.size()) {
                return lines.get(line0);
            }
        } catch (Exception ignore) {
            // unreadable — omit the inline text
        }
        return "";
    }

    private String rel(Path file, ToolContext context) {
        try {
            return context.getWorkingDirectory().toAbsolutePath().relativize(file.toAbsolutePath()).toString();
        } catch (IllegalArgumentException e) {
            return file.toString();
        }
    }

    private String projectIdFor(JsonNode params, ToolContext context) {
        String projectId = text(params, "project_id");
        if (!projectId.isEmpty()) {
            return projectId;
        }
        Path name = context.getWorkingDirectory().getFileName();
        return name != null ? name.toString() : "default";
    }

    private ToolResult truncate(ToolResult result, int maxTokens) {
        if (maxTokens <= 0 || result.isError()) {
            return result;
        }
        String truncated = LocalCodeIndexTool.truncateToTokenBudget(result.getOutput(), maxTokens);
        if (truncated.equals(result.getOutput())) {
            return result;
        }
        return new ToolResult(result.getTitle(), truncated, result.getMetadata(), result.isError());
    }

    private static void appendContainer(StringBuilder sb, String container) {
        if (container != null && !container.isBlank()) {
            sb.append(" (").append(container).append(')');
        }
    }

    private static String diagnosticTag(Diagnostic d) {
        List<String> parts = new ArrayList<>();
        if (d.getSource() != null && !d.getSource().isBlank()) {
            parts.add(d.getSource());
        }
        if (d.getCode() != null) {
            if (d.getCode().isLeft() && d.getCode().getLeft() != null) {
                parts.add(d.getCode().getLeft());
            } else if (d.getCode().isRight() && d.getCode().getRight() != null) {
                parts.add(String.valueOf(d.getCode().getRight()));
            }
        }
        return String.join("/", parts);
    }

    private static String severityName(DiagnosticSeverity severity) {
        return severity != null ? severity.name() : "Unknown";
    }

    private static String kindName(SymbolKind kind) {
        return kind != null ? kind.name() : "Symbol";
    }

    private static Path uriToPath(String uri) {
        try {
            if (uri.startsWith("file:")) {
                return Path.of(URI.create(uri));
            }
            return Path.of(uri);
        } catch (RuntimeException e) {
            return Path.of(uri.replaceFirst("^file://", ""));
        }
    }

    private static String simpleName(String symbol) {
        int dot = symbol.lastIndexOf('.');
        int hash = symbol.lastIndexOf('#');
        int cut = Math.max(dot, hash);
        return cut >= 0 && cut < symbol.length() - 1 ? symbol.substring(cut + 1) : symbol;
    }

    private static String oneLine(String message) {
        return message == null ? "" : message.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static String nz(String value) {
        return value != null ? value : "";
    }

    private static String text(JsonNode params, String key) {
        return params.path(key).asText("").trim();
    }

    /** A string-array parameter, also accepting one comma-separated string. */
    private static List<String> stringList(JsonNode params, String key) {
        JsonNode node = params.get(key);
        List<String> out = new ArrayList<>();
        if (node == null || node.isNull()) {
            return out;
        }
        if (node.isArray()) {
            node.forEach(n -> {
                String s = n.asText("").trim();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            });
        } else {
            for (String s : node.asText("").split(",")) {
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    private static Integer intOrNull(JsonNode params, String key) {
        JsonNode node = params.get(key);
        return node != null && node.isNumber() ? node.asInt() : null;
    }

    private static Integer intVal(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value != null ? value.toString() : null;
    }

    // ── Schema helpers ───────────────────────────────────────────────────────

    private static void strProp(ObjectNode props, String name, String desc) {
        ObjectNode node = props.putObject(name);
        node.put("type", "string");
        node.put("description", desc);
    }

    private static void stringListProp(ObjectNode props, String name, String desc) {
        ObjectNode node = props.putObject(name);
        node.put("type", "array");
        node.putObject("items").put("type", "string");
        node.put("description", desc);
    }

    private static void intProp(ObjectNode props, String name, String desc) {
        ObjectNode node = props.putObject(name);
        node.put("type", "integer");
        node.put("description", desc);
    }

    private static void boolProp(ObjectNode props, String name, String desc) {
        ObjectNode node = props.putObject(name);
        node.put("type", "boolean");
        node.put("description", desc);
    }
}
