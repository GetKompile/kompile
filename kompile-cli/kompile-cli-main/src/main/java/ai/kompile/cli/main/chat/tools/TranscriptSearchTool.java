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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.ArchiveBlobSyncService;
import ai.kompile.cli.common.blob.ArchiveIndexStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.chat.vcc.ViewOrientedConversationCompiler;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.ConversationSearchIndex;
import ai.kompile.cli.main.chat.context.VccCompactionSupport;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.BufferedReader;
import java.util.Set;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Tool that searches and retrieves previous conversation transcripts across all agents.
 * <p>
 * Actions:
 * <ul>
 *   <li><b>list</b> - List saved conversations with optional ID-prefix and agent filters</li>
 *   <li><b>read</b> - Read a session by exact ID or unique ID prefix, with lossless line pagination</li>
 *   <li><b>fulltext</b> - Explicit indexed FTS5 syntax, BM25 ranking and bounded snippets/pages</li>
 *   <li><b>rebuild_index</b> - Recreate projection rows from sources without changing history</li>
 *   <li><b>search</b> - Grep-style search across all transcripts, with regex or literal
 *       pattern, optional filters (agent, session_id), configurable context lines, case
 *       sensitivity, inverted match, files-with-matches mode, and line numbers.
 *       Without a content pattern, session_id performs an ID-prefix lookup.</li>
 *   <li><b>recent</b> - Get the N most recent conversation summaries</li>
 * </ul>
 */
public class TranscriptSearchTool implements CliTool {

    private static final int DEFAULT_MAX_RESULTS = 50;
    private static final int MAX_TRANSCRIPT_LINES = 500;

    @Override
    public String id() { return "transcript_search"; }

    @Override
    public String description() {
        return "Grep across saved conversation transcripts from all agents. Actions: " +
                "'list' (conversations, optionally filtered by session-ID prefix or agent), " +
                "'read' (paged transcript by exact ID or unique prefix), 'recent' (N most recent), " +
                "'fulltext' (explicit indexed FTS5/BM25 search, not regex), 'rebuild_index' (rebuild disposable projection), " +
                "'vcc_ui' (VCC UI overview with one-line tool summaries and full-view line pointers), " +
                "'vcc_full' (resolve exact line range in the VCC full view coordinate system), " +
                "'vcc_grep' (VCC adaptive/transposed role-tagged search with block line-range pointers), " +
                "and 'search' (grep-style search, or ID-prefix lookup without a pattern). " +
                "Content search supports regex/literal patterns, agent/session filters, " +
                "context lines (before/after/context), case sensitivity, inverted match, " +
                "files-with-matches mode, line numbers, and offset paging of matches. " +
                "Useful for recalling context from prior sessions after compaction.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode schema = om.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");

        prop(props, "action", "string",
                "Action: 'list', 'read', 'search', 'recent', 'fulltext', 'rebuild_index', 'vcc_ui', 'vcc_full', or 'vcc_grep'");
        prop(props, "session_id", "string",
                "Session ID or literal, case-sensitive ID prefix for 'list' and 'search'. " +
                        "For 'read', an exact ID wins; a prefix must match exactly one session. " +
                        "Example: 'abc123' matches IDs beginning with 'abc123' (no wildcard needed).");
        prop(props, "pattern", "string",
                "Content pattern for 'search' (regex by default; set 'literal' to true for plain text). " +
                        "Omit when supplying 'session_id' to list matching IDs without searching content.");
        prop(props, "query", "string",
                "For 'search': alias for 'pattern' (backward compatibility). For 'fulltext': raw FTS5 query " +
                        "(tokens, quoted phrases, prefixes, AND/OR/NOT); ranked by BM25, never interpreted as regex.");
        prop(props, "literal", "boolean",
                "If true, treat 'pattern' as literal text, not a regex (default: false).");
        prop(props, "case_sensitive", "boolean",
                "If true, content matching is case-sensitive (default: false). ID prefixes are always case-sensitive.");
        prop(props, "invert", "boolean",
                "If true, return lines that do NOT match the pattern (grep -v, default: false).");
        prop(props, "before", "integer",
                "Lines of context before each match (grep -B). Default: 1.");
        prop(props, "after", "integer",
                "Lines of context after each match (grep -A). Default: 1.");
        prop(props, "context", "integer",
                "Lines of context before AND after (grep -C). If set, overrides 'before' and 'after'.");
        prop(props, "agent", "string",
                "For 'list', 'search', and 'fulltext', filter to conversations whose recorded agent name contains this value " +
                        "(case-insensitive substring). Example: 'claude', 'gpt'.");
        prop(props, "title", "string",
                "For 'list' and 'search', filter to conversations whose title contains this value " +
                        "(case-insensitive substring). Omit 'pattern' with 'title' on 'search' to find conversations by title.");
        prop(props, "max_results", "integer",
                "Maximum content matches for 'search' (default: 50), or sessions for 'list' / " +
                        "ID-only 'search' (default: all).");
        prop(props, "files_with_matches", "boolean",
                "If true, print only session IDs that contain a match (grep -l, default: false).");
        prop(props, "line_numbers", "boolean",
                "If true, prefix each match line with its line number (default: true).");
        prop(props, "count", "integer",
                "Number of results for 'recent' action (default: 5).");
        prop(props, "offset", "integer",
                "For 'read': starting line (1-based, default 1). For 'search'/'fulltext': match offset (0-based, default 0); continue with metadata.nextOffset.");
        prop(props, "limit", "integer",
                "For 'read': lines per page (1..2000, default 500), preserving entire long lines. " +
                        "For 'fulltext': hits per page (1..200, default 50); metadata.nextOffset continues the page.");
        prop(props, "project", "string", "Fulltext project directory filter: exact path or directory suffix.");
        prop(props, "since", "string", "Fulltext: inclusive recorded session start date/time (YYYY-MM-DD or local YYYY-MM-DD HH:mm:ss).");
        prop(props, "until", "string", "Fulltext: inclusive recorded session start date/time; a date includes that whole day.");
        prop(props, "include_remote", "boolean", "For 'fulltext' and 'read': also query configured remote/archived blob stores (default false).");
        prop(props, "store", "string", "Optional blob store name (or 'all') when include_remote=true.");
        prop(props, "include_peers", "boolean", "For 'fulltext', 'search', and 'read': also query registered TLS peers server-side without transferring transcripts (default false).");
        prop(props, "peer", "string", "Optional paired TLS peer name (or 'all') to search or read remote peer transcripts.");
        prop(props, "include_sources", "boolean", "For 'fulltext', 'search', and 'read': also query all enabled harness sources supporting transcripts (mixing peers, blob stores, local dirs & external harnesses; default false).");
        prop(props, "source", "string", "Optional configured harness source name (or 'all') to search or read transcripts from.");
        prop(props, "chain", "integer", "For VCC actions ('vcc_ui', 'vcc_full', 'vcc_grep'): 1-based compaction epoch chain index (0 = all chains for vcc_ui/vcc_grep, or latest chain for vcc_full).");
        prop(props, "modality", "string", "For 'vcc_grep': 'index' (default, flat role-tagged block list) or 'document' (structure-preserving adaptive view in conversation order).");
        prop(props, "truncate", "integer", "For 'vcc_ui': assistant block token truncation limit (default 128).");
        prop(props, "truncate_user", "integer", "For 'vcc_ui': user block token truncation limit (default 256).");

        schema.putArray("required").add("action");
        return schema;
    }

    private static void prop(ObjectNode props, String name, String type, String description) {
        ObjectNode p = props.putObject(name);
        p.put("type", type);
        p.put("description", description);
    }

    @Override
    public String permissionKey() { return "transcript_search"; }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Search conversation transcripts");

        String action = params.path("action").asText("");

        switch (action) {
            case "list":
                return listConversations(params);
            case "read":
                return readTranscript(params);
            case "fulltext":
                return fulltext(params);
            case "rebuild_index":
                try {
                    searchIndex().rebuild();
                    return ToolResult.success("Rebuilt disposable conversation search index from transcript and catalog sources.");
                } catch (IOException | java.sql.SQLException e) {
                    return ToolResult.error("Error rebuilding conversation search index: " + e.getMessage());
                }
            case "search":
                return searchTranscripts(params);
            case "recent":
                return recentConversations(params.path("count").asInt(5));
            case "vcc_ui":
                return vccUiView(params, context);
            case "vcc_full":
                return vccFullView(params, context);
            case "vcc_grep":
                return vccAdaptiveGrep(params, context);
            default:
                return ToolResult.error("Unknown action: " + action +
                        ". Use 'list', 'read', 'search', 'recent', 'fulltext', 'rebuild_index', 'vcc_ui', 'vcc_full', or 'vcc_grep'.");
        }
    }

    private List<ChatHistory.ConversationSummary> filteredConversations(JsonNode params) {
        String sessionPrefix = params.path("session_id").asText("").trim();
        String agentFilter = params.path("agent").asText("").trim().toLowerCase(Locale.ROOT);
        String titleFilter = params.path("title").asText("").trim().toLowerCase(Locale.ROOT);
        return ChatHistory.listConversations().stream()
                .filter(c -> c.sessionId().startsWith(sessionPrefix))
                .filter(c -> agentFilter.isEmpty()
                        || (c.agent() != null && c.agent().toLowerCase(Locale.ROOT).contains(agentFilter)))
                .filter(c -> titleFilter.isEmpty()
                        || (c.title() != null && c.title().toLowerCase(Locale.ROOT).contains(titleFilter)))
                .toList();
    }

    private ToolResult listConversations(JsonNode params) {
        List<ChatHistory.ConversationSummary> convos = filteredConversations(params);
        if (convos.isEmpty()) {
            return ToolResult.success("No saved conversations found matching the supplied filters.");
        }

        int maxResults = params.path("max_results").asInt(Integer.MAX_VALUE);
        if (maxResults <= 0) maxResults = Integer.MAX_VALUE;
        int limit = Math.min(maxResults, convos.size());
        StringBuilder sb = new StringBuilder();
        sb.append("Saved conversations (").append(limit).append(" of ")
                .append(convos.size()).append(" matching):\n\n");
        for (ChatHistory.ConversationSummary c : convos.subList(0, limit)) {
            sb.append(String.format("  %-24s  %-20s  agent=%-8s  %s%n",
                    c.sessionId(), c.started(), c.agent(),
                    c.title().isEmpty() ? "(empty)" : c.title()));
        }
        if (limit < convos.size()) {
            sb.append("\n... (truncated at max_results=").append(maxResults).append(")\n");
        }
        return ToolResult.success("transcript_search: list", sb.toString(),
                Map.of("count", limit, "total", convos.size(), "truncated", limit < convos.size()));
    }

    private List<String> matchingTranscriptIds(String prefix) throws IOException {
        Path directory = KompileHome.homeDirectory().toPath().resolve("conversations");
        if (!Files.exists(directory)) return List.of();
        // Resolve against filenames, including header-only or unreadable transcripts.
        // Conversation summaries intentionally omit those and cannot establish uniqueness.
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> file.getFileName().toString())
                    .filter(name -> name.endsWith(".txt"))
                    .map(name -> name.substring(0, name.length() - 4))
                    .filter(id -> id.startsWith(prefix))
                    .sorted()
                    .toList();
        }
    }

    private ToolResult readTranscript(JsonNode params) {
        String sessionId = params.path("session_id").asText("").trim();
        int offset = params.path("offset").asInt(1);
        int limit = params.path("limit").asInt(MAX_TRANSCRIPT_LINES);
        if (offset < 1 || limit < 1 || limit > 2000) {
            return ToolResult.error("read requires offset >= 1 and limit between 1 and 2000");
        }
        if (sessionId.isEmpty()) {
            return ToolResult.error("session_id is required for 'read' action");
        }
        if (sessionId.contains("/") || sessionId.contains("\\") || sessionId.equals(".") || sessionId.equals("..")) {
            return ToolResult.error("session_id must be a transcript ID, not a path");
        }
        String explicitSource = params.path("source").asText("").trim();
        if (!explicitSource.isEmpty() && !"all".equalsIgnoreCase(explicitSource)) {
            return readSourceTranscript(explicitSource, sessionId, offset, limit);
        }
        String explicitPeer = params.path("peer").asText("").trim();
        if (!explicitPeer.isEmpty() && !"all".equalsIgnoreCase(explicitPeer)) {
            return readPeerTranscript(explicitPeer, sessionId, offset, limit);
        }

        if (!ChatHistory.exists(sessionId)) {
            List<String> matches;
            try {
                matches = matchingTranscriptIds(sessionId);
            } catch (IOException e) {
                return ToolResult.error("Error resolving transcript prefix: " + e.getMessage());
            }
            if (matches.isEmpty()) {
                if (shouldQuerySources(params)) {
                    ToolResult srcRead = readFromAnySource(sessionId, offset, limit);
                    if (srcRead != null) {
                        return srcRead;
                    }
                }
                if (shouldQueryPeers(params)) {
                    ToolResult peerRead = readFromAnyPeer(sessionId, offset, limit);
                    if (peerRead != null) {
                        return peerRead;
                    }
                }
                if (params.path("include_remote").asBoolean(false) || !params.path("store").asText("").isBlank()) {
                    return readRemoteTranscript(params, sessionId, offset, limit);
                }
                return ToolResult.error("No transcript found for session ID or prefix: " + sessionId);
            }
            if (matches.size() > 1) {
                return ToolResult.error("Ambiguous session ID prefix: " + sessionId +
                        " (" + matches.size() + " sessions). Supply a longer prefix or an exact ID.\n" +
                        String.join("\n", matches.subList(0, Math.min(10, matches.size()))));
            }
            sessionId = matches.get(0);
        }

        try {
            Path file = new ChatHistory(sessionId).getTranscriptFile();
            StringBuilder page = new StringBuilder();
            int total = 0, returned = 0;
            boolean nonBlank = false;
            try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    total++;
                    nonBlank |= !line.isBlank();
                    if (total >= offset && returned < limit) {
                        page.append(line).append('\n');
                        returned++;
                    }
                }
            }
            if (!nonBlank) return ToolResult.success("Transcript is empty for session: " + sessionId);
            boolean more = (long) offset + returned <= total;
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("sessionId", sessionId);
            metadata.put("totalLines", total);
            metadata.put("offset", offset);
            metadata.put("returnedLines", returned);
            metadata.put("truncated", more);
            metadata.put("nextOffset", more ? offset + returned : null);
            if (more) page.append("\n... (continued: read session_id=").append(sessionId)
                    .append(" offset=").append(offset + returned).append(" limit=").append(limit).append(")\n");
            return ToolResult.success("transcript: " + sessionId, page.toString(), metadata);
        } catch (IOException e) {
            return ToolResult.error("Error reading transcript: " + e.getMessage());
        }
    }

    private ToolResult searchTranscripts(JsonNode params) {
        String pattern = params.path("pattern").asText("");
        if (pattern.isEmpty()) {
            pattern = params.path("query").asText("");
        }
        if (pattern.isEmpty()) {
            if (!params.path("session_id").asText("").trim().isEmpty()
                    || !params.path("title").asText("").trim().isEmpty()) {
                return listConversations(params);
            }
            return ToolResult.error("'pattern' (or 'query'), 'title', or a 'session_id' prefix is required for 'search' action");
        }

        boolean literal = params.path("literal").asBoolean(false);
        boolean caseSensitive = params.path("case_sensitive").asBoolean(false);
        boolean invert = params.path("invert").asBoolean(false);
        boolean filesWithMatches = params.path("files_with_matches").asBoolean(false);
        boolean lineNumbers = params.path("line_numbers").asBoolean(true);
        int maxResults = params.path("max_results").asInt(DEFAULT_MAX_RESULTS);
        if (maxResults <= 0) maxResults = DEFAULT_MAX_RESULTS;
        int offset = params.path("offset").asInt(0);
        if (offset < 0 || offset > Integer.MAX_VALUE - maxResults) {
            return ToolResult.error("offset must be non-negative and leave room for a page");
        }

        int before;
        int after;
        if (params.has("context") && !params.get("context").isNull()) {
            int c = Math.max(0, params.get("context").asInt(0));
            before = c;
            after = c;
        } else {
            before = Math.max(0, params.path("before").asInt(1));
            after = Math.max(0, params.path("after").asInt(1));
        }

        String agentFilter = params.path("agent").asText("").trim().toLowerCase(Locale.ROOT);

        Pattern compiled;
        try {
            int flags = caseSensitive ? 0 : Pattern.CASE_INSENSITIVE;
            compiled = literal
                    ? Pattern.compile(Pattern.quote(pattern), flags)
                    : Pattern.compile(pattern, flags);
        } catch (PatternSyntaxException e) {
            return ToolResult.error("Invalid regex pattern: " + e.getMessage() +
                    ". Set 'literal' to true to search literally.");
        }

        List<ChatHistory.ConversationSummary> convos = filteredConversations(params);
        if (convos.isEmpty() && !shouldQueryPeers(params) && !shouldQuerySources(params)) {
            return ToolResult.success("No saved conversations to search matching the supplied filters.");
        }

        int scanned = 0;
        int filesMatched = 0;
        int totalMatches = 0;
        int skippedMatches = 0;
        boolean truncated = false;
        StringBuilder sb = new StringBuilder();

        outer:
        for (ChatHistory.ConversationSummary c : convos) {
            scanned++;

            String content;
            try {
                content = new ChatHistory(c.sessionId()).readTranscript();
            } catch (IOException e) {
                continue;
            }
            if (content == null) continue;

            String[] lines = content.split("\n", -1);
            List<int[]> matchRanges = new ArrayList<>();
            int fileMatchCount = 0;

            for (int i = 0; i < lines.length; i++) {
                boolean matched = compiled.matcher(lines[i]).find();
                if (invert) matched = !matched;
                if (!matched) continue;

                if (skippedMatches < offset) {
                    skippedMatches++;
                    continue;
                }
                if (totalMatches >= maxResults) {
                    truncated = true;
                    break;
                }
                fileMatchCount++;
                totalMatches++;
                int start = Math.max(0, i - before);
                int end = Math.min(lines.length - 1, i + after);
                matchRanges.add(new int[]{start, i, end});
            }

            if (fileMatchCount == 0) {
                if (truncated) break outer;
                continue;
            }
            filesMatched++;

            if (filesWithMatches) {
                sb.append(c.sessionId())
                        .append("  (agent=").append(c.agent() == null || c.agent().isEmpty() ? "?" : c.agent())
                        .append(", matches=").append(fileMatchCount)
                        .append(")\n");
            } else {
                sb.append("Session: ").append(c.sessionId())
                        .append("  agent=").append(c.agent() == null || c.agent().isEmpty() ? "?" : c.agent())
                        .append("  (").append(c.started()).append(")\n");

                List<int[]> merged = mergeRanges(matchRanges);
                boolean[] isMatchLine = new boolean[lines.length];
                for (int[] m : matchRanges) {
                    isMatchLine[m[1]] = true;
                }

                for (int r = 0; r < merged.size(); r++) {
                    int[] range = merged.get(r);
                    int rStart = range[0];
                    int rEnd = range[1];
                    for (int j = rStart; j <= rEnd; j++) {
                        String prefix = isMatchLine[j] ? ">>> " : "    ";
                        if (lineNumbers) {
                            sb.append(prefix)
                                    .append(String.format("%6d: ", j + 1))
                                    .append(lines[j])
                                    .append("\n");
                        } else {
                            sb.append(prefix).append(lines[j]).append("\n");
                        }
                    }
                    if (r < merged.size() - 1) {
                        sb.append("    --\n");
                    }
                }
                sb.append("\n");
            }

            if (truncated) break outer;
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("pattern", pattern);
        meta.put("literal", literal);
        meta.put("caseSensitive", caseSensitive);
        meta.put("invert", invert);
        meta.put("agent", agentFilter.isEmpty() ? null : agentFilter);
        meta.put("scanned", scanned);
        meta.put("filesMatched", filesMatched);
        meta.put("matches", totalMatches);
        meta.put("offset", offset);
        meta.put("nextOffset", truncated ? offset + totalMatches : null);
        meta.put("truncated", truncated);

        if (totalMatches == 0) {
            if (shouldQueryPeers(params) || shouldQuerySources(params)) {
                StringBuilder extOut = new StringBuilder("No local matches found for: " + pattern
                        + " (scanned " + scanned + " conversation" + (scanned == 1 ? "" : "s") + ")\n");
                if (shouldQueryPeers(params)) {
                    appendPeerTranscriptHits(params, pattern, !literal, caseSensitive, extOut, meta);
                }
                if (shouldQuerySources(params)) {
                    appendSourceTranscriptHits(params, pattern, extOut, meta);
                }
                return ToolResult.success("transcript_search: " + pattern, extOut.toString(), meta);
            }
            return ToolResult.success(
                    "transcript_search: " + pattern,
                    "No matches found for: " + pattern +
                            " (scanned " + scanned + " conversation" + (scanned == 1 ? "" : "s") + ")",
                    meta);
        }

        String title = (filesWithMatches ? "transcript_search -l: " : "transcript_search: ") + pattern;
        if (truncated) {
            sb.append("\n... (truncated at max_results=").append(maxResults)
                    .append("; continue with the same filters and offset=").append(offset + totalMatches).append(")\n");
        }
        if (shouldQueryPeers(params)) {
            appendPeerTranscriptHits(params, pattern, !literal, caseSensitive, sb, meta);
        }
        if (shouldQuerySources(params)) {
            appendSourceTranscriptHits(params, pattern, sb, meta);
        }
        return ToolResult.success(title, sb.toString(), meta);
    }

    private ConversationSearchIndex searchIndex() {
        return new ConversationSearchIndex(KompileHome.homeDirectory().toPath().resolve("conversations"));
    }

    private ToolResult fulltext(JsonNode params) {
        String query = params.path("query").asText(params.path("pattern").asText(""));
        if (params.path("literal").asBoolean(false) || params.path("invert").asBoolean(false)
                || params.path("case_sensitive").asBoolean(false) || params.path("files_with_matches").asBoolean(false)) {
            return ToolResult.error("fulltext uses FTS5 syntax, not grep options. Use action=search for exact regex/literal behavior.");
        }
        try {
            ConversationSearchIndex.Page page = searchIndex().search(query,
                    params.path("session_id").asText("").trim(), params.path("agent").asText("").trim(),
                    params.path("project").asText("").trim(), params.path("since").asText("").trim(),
                    params.path("until").asText("").trim(), params.path("offset").asInt(0),
                    params.path("limit").asInt(params.path("max_results").asInt(DEFAULT_MAX_RESULTS)));
            StringBuilder output = new StringBuilder("Indexed fulltext hits (BM25; lower score ranks first):\n");
            for (ConversationSearchIndex.Hit hit : page.hits()) {
                output.append(hit.sessionId()).append(':').append(hit.line()).append(" chunk=")
                        .append(hit.chunk()).append(" agent=").append(hit.agent()).append(" project=")
                        .append(hit.project()).append('\n').append(hit.snippet()).append('\n');
            }
            if (page.hits().isEmpty()) output.append("No fulltext matches.\n");
            if (page.nextOffset() != null) output.append("Continue with offset=").append(page.nextOffset()).append('\n');
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("mode", "fts5"); metadata.put("matches", page.hits().size());
            metadata.put("offset", page.offset()); metadata.put("nextOffset", page.nextOffset());
            metadata.put("truncated", page.nextOffset() != null);

            if (params.path("include_remote").asBoolean(false) || !params.path("store").asText("").isBlank()) {
                appendRemoteFulltextHits(params, query, output, metadata);
            }
            if (shouldQueryPeers(params)) {
                appendPeerTranscriptHits(params, query, false, false, output, metadata);
            }
            if (shouldQuerySources(params)) {
                appendSourceTranscriptHits(params, query, output, metadata);
            }
            return ToolResult.success("transcript_search: fulltext", output.toString(), metadata);
        } catch (IllegalArgumentException | IOException | java.sql.SQLException e) {
            return ToolResult.error("Indexed fulltext search failed: " + e.getMessage() +
                    ". FTS5 queries are not regex; use action=search for grep behavior.");
        }
    }

    private void appendRemoteFulltextHits(JsonNode params, String query, StringBuilder output,
                                          Map<String, Object> metadata) throws IOException {
        Path home = KompileHome.homeDirectory().toPath();
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(home));
        if (cfg.stores.isEmpty()) {
            return;
        }
        String storeFilter = params.path("store").asText("all").trim();
        BlobStoreRegistry registry = new BlobStoreRegistry(home);
        ArchiveBlobSyncService syncService = new ArchiveBlobSyncService(home, null);
        ArchiveIndexStore.Query remoteQuery = new ArchiveIndexStore.Query(
                query,
                storeFilter,
                "",
                "chats",
                "all",
                params.path("session_id").asText("").trim(),
                params.path("agent").asText("").trim(),
                params.path("project").asText("").trim(),
                0,
                params.path("limit").asInt(params.path("max_results").asInt(DEFAULT_MAX_RESULTS)));
        Map<String, ArchiveBlobStore> opened = registry.openStores(cfg, storeFilter);
        try {
            ArchiveIndexStore.Page remotePage = syncService.search(opened, cfg, remoteQuery, true);
            metadata.put("remoteMatches", remotePage.hits().size());
            metadata.put("remoteShards", remotePage.shardsSearched());
            if (!remotePage.hits().isEmpty()) {
                output.append("\nRemote / archived blob store hits (").append(remotePage.hits().size())
                        .append(" across ").append(remotePage.shardsSearched()).append(" shard(s)):\n");
                for (ArchiveIndexStore.Hit h : remotePage.hits()) {
                    output.append('[').append(h.store()).append('/').append(h.host()).append(' ')
                            .append(h.scope()).append("] ").append(h.sessionId()).append(':').append(h.line())
                            .append(" agent=").append(h.agent()).append(" project=").append(h.project())
                            .append('\n').append(h.snippet()).append('\n');
                }
            }
        } finally {
            for (ArchiveBlobStore s : opened.values()) {
                try { s.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static boolean shouldQueryPeers(JsonNode params) {
        return params.path("include_peers").asBoolean(false)
                || !params.path("peer").asText("").trim().isEmpty();
    }

    private static boolean shouldQuerySources(JsonNode params) {
        if (!params.path("source").asText("").trim().isEmpty()) {
            return true;
        }
        if (params.has("include_sources")) {
            return params.path("include_sources").asBoolean(false);
        }
        if (shouldQueryPeers(params)) {
            return false;
        }
        return hasAutoTranscriptSources();
    }

    private static boolean hasAutoTranscriptSources() {
        try {
            Path home = KompileHome.homeDirectory().toPath();
            if (!Files.isRegularFile(HarnessSourceConfig.configFile(home))) {
                return false;
            }
            HarnessSourceConfig cfg = HarnessSourceConfig.load(home);
            for (HarnessSourceConfig.SourceEntry se : cfg.sources.values()) {
                if (se != null && se.enabled && se.autoIncludeInSearch && se.allowsRead()
                        && se.componentSet().contains(HarnessComponent.TRANSCRIPTS)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            // Fall back to local-only when config cannot be read.
        }
        return false;
    }

    private void appendSourceTranscriptHits(JsonNode params, String query,
                                            StringBuilder output, Map<String, Object> metadata) {
        String sourceFilter = params.path("source").asText("").trim();
        boolean explicit = !sourceFilter.isEmpty() && !"all".equalsIgnoreCase(sourceFilter);
        int cap = params.path("limit").asInt(params.path("max_results").asInt(DEFAULT_MAX_RESULTS));
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), null);
            ObjectNode res = svc.search(query, Set.of(HarnessComponent.TRANSCRIPTS),
                    explicit ? sourceFilter : "all", false, !explicit, cap);
            int count = res.path("hitCount").asInt(0);
            metadata.put("sourceMatches", count);
            if (count > 0) {
                output.append("\nExternal source transcript hits (").append(count).append(" hit(s)):\n");
                for (JsonNode h : res.path("hits")) {
                    output.append("[source:").append(h.path("source").asText())
                            .append(" (").append(h.path("sourceType").asText()).append(")] ")
                            .append(h.path("path").asText()).append(':').append(h.path("line").asInt(1))
                            .append('\n').append(h.path("snippet").asText("")).append('\n');
                }
            }
            if (res.has("sourceErrors")) {
                output.append("\nSource notes:\n");
                res.path("sourceErrors").fields().forEachRemaining(e ->
                        output.append("- source:").append(e.getKey()).append(": ").append(e.getValue().asText()).append('\n'));
            }
        } catch (Exception e) {
            metadata.put("sourceError", e.getMessage());
        }
    }

    private ToolResult readSourceTranscript(String sourceId, String sessionId, int offset, int limit) {
        try {
            HarnessSourceService svc = new HarnessSourceService(KompileHome.homeDirectory().toPath(), null);
            ObjectNode resp;
            try {
                resp = svc.read(sourceId, HarnessComponent.TRANSCRIPTS, sessionId, offset, limit);
            } catch (IOException first) {
                if (!sessionId.endsWith(".txt")) {
                    resp = svc.read(sourceId, HarnessComponent.TRANSCRIPTS, sessionId + ".txt", offset, limit);
                } else {
                    throw first;
                }
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("source", sourceId);
            meta.put("sourceType", resp.path("sourceType").asText(""));
            meta.put("sessionId", sessionId);
            meta.put("totalLines", resp.path("totalLines").asInt());
            meta.put("offset", resp.path("offset").asInt(offset));
            meta.put("returnedLines", resp.path("returnedLines").asInt());
            meta.put("truncated", resp.path("truncated").asBoolean(false));
            return ToolResult.success("transcript [source:" + sourceId + "]: " + sessionId,
                    resp.path("content").asText(""), meta);
        } catch (Exception e) {
            return ToolResult.error("Failed to read transcript from source '" + sourceId + "': " + e.getMessage());
        }
    }

    private ToolResult readFromAnySource(String sessionId, int offset, int limit) {
        try {
            HarnessSourceConfig cfg = HarnessSourceConfig.load(KompileHome.homeDirectory().toPath());
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !se.allowsRead() || !se.componentSet().contains(HarnessComponent.TRANSCRIPTS)) {
                    continue;
                }
                ToolResult candidate = readSourceTranscript(e.getKey(), sessionId, offset, limit);
                if (!candidate.isError()) {
                    return candidate;
                }
            }
        } catch (IOException ignored) { }
        return null;
    }

    private void appendPeerTranscriptHits(JsonNode params, String query, boolean regex, boolean caseSensitive,
                                          StringBuilder output, Map<String, Object> metadata) {
        String peerFilter = params.path("peer").asText("").trim();
        if (peerFilter.isEmpty()) {
            peerFilter = "all";
        }
        ObjectNode req = JsonUtils.standardMapper().createObjectNode()
                .put("query", query)
                .put("limit", params.path("limit").asInt(params.path("max_results").asInt(DEFAULT_MAX_RESULTS)))
                .put("regex", regex)
                .put("caseSensitive", caseSensitive);
        req.putArray("components").add(SyncCatalog.TRANSCRIPTS);
        for (String field : List.of("agent", "project", "since", "until")) {
            String v = params.path(field).asText("").trim();
            if (!v.isEmpty()) req.put(field, v);
        }
        try {
            PeerSearchClient.SearchResult res = PeerSearchClient.search(
                    KompileHome.homeDirectory().toPath(), null, peerFilter, false, req);
            metadata.put("peerMatches", res.peerHits().size());
            metadata.put("peersQueried", res.peersQueried());
            if (!res.peerErrors().isEmpty()) {
                metadata.put("peerErrors", res.peerErrors());
            }
            if (!res.peerHits().isEmpty()) {
                output.append("\nPeer transcript hits (").append(res.peerHits().size())
                        .append(" across ").append(res.peersQueried().size()).append(" peer(s)):\n");
                for (ObjectNode h : res.peerHits()) {
                    output.append("[peer:").append(h.path("peer").asText("?")).append("] ")
                            .append(h.path("sessionId").asText(h.path("path").asText("")))
                            .append(':').append(h.path("line").asInt(1));
                    if (!h.path("agent").asText("").isEmpty()) output.append(" agent=").append(h.path("agent").asText());
                    if (!h.path("project").asText("").isEmpty()) output.append(" project=").append(h.path("project").asText());
                    output.append('\n').append(h.path("snippet").asText("")).append('\n');
                }
            }
            if (!res.peerErrors().isEmpty()) {
                output.append("\nPeer notes:\n");
                res.peerErrors().forEach((p, err) -> output.append("- peer:").append(p).append(": ").append(err).append('\n'));
            }
        } catch (IOException e) {
            metadata.put("peerError", e.getMessage());
            output.append("\nPeer transcript search failed: ").append(e.getMessage()).append('\n');
        }
    }

    private ToolResult readPeerTranscript(String peerName, String sessionId, int offset, int limit) {
        try {
            ObjectNode resp = PeerSearchClient.readFromPeer(
                    KompileHome.homeDirectory().toPath(),
                    peerName, SyncCatalog.TRANSCRIPTS, sessionId, "global", offset, limit);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("peer", peerName);
            meta.put("sessionId", sessionId);
            meta.put("totalLines", resp.path("totalLines").asInt());
            meta.put("offset", resp.path("offset").asInt(offset));
            meta.put("returnedLines", resp.path("returnedLines").asInt());
            meta.put("truncated", resp.path("truncated").asBoolean(false));
            if (resp.hasNonNull("nextOffset")) {
                meta.put("nextOffset", resp.path("nextOffset").asInt());
            }
            StringBuilder page = new StringBuilder(resp.path("content").asText(""));
            if (resp.path("truncated").asBoolean(false) && resp.hasNonNull("nextOffset")) {
                page.append("\n... (continued: read peer=").append(peerName)
                        .append(" session_id=").append(sessionId)
                        .append(" offset=").append(resp.path("nextOffset").asInt())
                        .append(" limit=").append(limit).append(")\n");
            }
            return ToolResult.success("transcript [peer:" + peerName + "]: " + sessionId, page.toString(), meta);
        } catch (IOException e) {
            return ToolResult.error("Failed to read transcript from peer '" + peerName + "': " + e.getMessage());
        }
    }

    private ToolResult readFromAnyPeer(String sessionId, int offset, int limit) {
        try {
            for (String peerName : PeerSearchClient.listTlsPeers(KompileHome.homeDirectory().toPath())) {
                ToolResult candidate = readPeerTranscript(peerName, sessionId, offset, limit);
                if (!candidate.isError()) {
                    return candidate;
                }
            }
        } catch (IOException ignored) {
            // Fall through to local/blob error.
        }
        return null;
    }

    private ToolResult readRemoteTranscript(JsonNode params, String sessionId, int offset, int limit) {
        ObjectNode req = JsonUtils.standardMapper().createObjectNode();
        req.put("action", "read");
        req.put("session_id", sessionId);
        req.put("offset", offset);
        req.put("limit", limit);
        String store = params.path("store").asText("").trim();
        if (!store.isEmpty()) {
            req.put("store", store);
        }
        return new BlobStoreTool(JsonUtils.standardMapper()).executeWithHome(
                req, KompileHome.homeDirectory().toPath(), null);
    }

    /**
     * Merge overlapping or adjacent context ranges so shared lines are printed once.
     * Entries are [contextStart, matchLine, contextEnd]; output is [start, end] pairs.
     * Assumes input is already in ascending order (matches are collected top-down).
     */
    private List<int[]> mergeRanges(List<int[]> ranges) {
        List<int[]> result = new ArrayList<>();
        if (ranges.isEmpty()) return result;
        int curStart = ranges.get(0)[0];
        int curEnd = ranges.get(0)[2];
        for (int k = 1; k < ranges.size(); k++) {
            int s = ranges.get(k)[0];
            int e = ranges.get(k)[2];
            if (s <= curEnd + 1) {
                if (e > curEnd) curEnd = e;
            } else {
                result.add(new int[]{curStart, curEnd});
                curStart = s;
                curEnd = e;
            }
        }
        result.add(new int[]{curStart, curEnd});
        return result;
    }

    private ToolResult recentConversations(int count) {
        List<ChatHistory.ConversationSummary> convos = ChatHistory.listConversations();
        if (convos.isEmpty()) {
            return ToolResult.success("No saved conversations found.");
        }

        int limit = Math.min(count, convos.size());
        StringBuilder sb = new StringBuilder();
        sb.append("Recent conversations (").append(limit).append(" of ").append(convos.size()).append("):\n\n");

        for (int i = 0; i < limit; i++) {
            ChatHistory.ConversationSummary c = convos.get(i);
            sb.append(String.format("  %-24s  %-20s  agent=%-8s  %s%n",
                    c.sessionId(), c.started(), c.agent(),
                    c.title().isEmpty() ? "(empty)" : c.title()));
        }

        return ToolResult.success("transcript_search: recent", sb.toString(),
                Map.of("count", limit, "total", convos.size()));
    }

    // ------------------------------------------------------------------------
    // VCC (View-oriented Conversation Compiler, arXiv:2603.29678) views
    // ------------------------------------------------------------------------

    private record ResolvedVccSession(
            String sessionId,
            List<ViewOrientedConversationCompiler.CompiledConversation> chains,
            String sourceKind) {
    }

    private ResolvedVccSession resolveVccSession(JsonNode params, ToolContext context) throws IOException {
        String requested = params.path("session_id").asText("").trim();
        if (requested.isEmpty() && context != null && context.getSessionId() != null) {
            requested = context.getSessionId().trim();
        }
        if (requested.isEmpty()) {
            throw new IllegalArgumentException("session_id is required (no active session id available).");
        }
        if (requested.contains("/") || requested.contains("\\") || requested.equals(".") || requested.equals("..")) {
            throw new IllegalArgumentException("session_id must be a transcript ID, not a path");
        }

        ObjectMapper mapper = JsonUtils.standardMapper();
        // 1. Prefer the durable ConversationLedger (contains lossless tool calls, results, errors & checkpoints)
        List<ViewOrientedConversationCompiler.CompiledConversation> ledgerChains =
                VccCompactionSupport.compileSessionLedger(requested, mapper);
        if (!ledgerChains.isEmpty()) {
            return new ResolvedVccSession(requested, ledgerChains, "ledger");
        }

        // 2. Resolve prefix against saved transcripts, then check its ledger first before plain text fallback
        String resolvedId = requested;
        if (!ChatHistory.exists(resolvedId)) {
            List<String> matches = matchingTranscriptIds(resolvedId);
            if (matches.isEmpty()) {
                throw new IllegalArgumentException("No conversation ledger or transcript found for session ID: " + requested);
            }
            if (matches.size() > 1) {
                throw new IllegalArgumentException("Ambiguous session ID prefix: " + requested
                        + " (" + matches.size() + " sessions). Supply a longer prefix or an exact ID.");
            }
            resolvedId = matches.get(0);
            ledgerChains = VccCompactionSupport.compileSessionLedger(resolvedId, mapper);
            if (!ledgerChains.isEmpty()) {
                return new ResolvedVccSession(resolvedId, ledgerChains, "ledger");
            }
        }

        String plain = new ChatHistory(resolvedId).readTranscript();
        ViewOrientedConversationCompiler.CompiledConversation compiled =
                VccCompactionSupport.compilePlainTranscript(plain, mapper);
        List<ViewOrientedConversationCompiler.CompiledConversation> chains =
                compiled.isEmpty() ? List.of() : List.of(compiled);
        return new ResolvedVccSession(resolvedId, chains, "transcript");
    }

    private static String vccChainLabel(String sessionId, int chainIndex1Based, int totalChains) {
        String shortId = sessionId.length() > 12
                ? "#" + sessionId.substring(sessionId.length() - 6)
                : sessionId;
        return totalChains > 1 ? shortId + "_" + chainIndex1Based : shortId;
    }

    private ToolResult vccUiView(JsonNode params, ToolContext context) {
        ResolvedVccSession resolved;
        try {
            resolved = resolveVccSession(params, context);
        } catch (IllegalArgumentException | IOException e) {
            return ToolResult.error(e.getMessage());
        }
        if (resolved.chains().isEmpty()) {
            return ToolResult.success("transcript_search: vcc_ui",
                    "Session " + resolved.sessionId() + " has no compiled conversation content.",
                    Map.of("sessionId", resolved.sessionId(), "chains", 0));
        }

        int requestedChain = params.path("chain").asInt(0);
        int truncate = params.path("truncate").asInt(ViewOrientedConversationCompiler.DEFAULT_TRUNCATE_TOKENS);
        int truncateUser = params.path("truncate_user").asInt(ViewOrientedConversationCompiler.DEFAULT_TRUNCATE_USER_TOKENS);

        List<ViewOrientedConversationCompiler.CompiledConversation> chains = resolved.chains();
        int fromIdx = 0;
        int toIdx = chains.size() - 1;
        if (requestedChain > 0) {
            if (requestedChain > chains.size()) {
                return ToolResult.error("Requested chain " + requestedChain
                        + " exceeds available chains (" + chains.size() + ").");
            }
            fromIdx = requestedChain - 1;
            toIdx = requestedChain - 1;
        }

        StringBuilder out = new StringBuilder();
        out.append("VCC UI View — session=").append(resolved.sessionId())
                .append(" source=").append(resolved.sourceKind())
                .append(" chains=").append(chains.size()).append('\n');
        out.append("Resolve any (ref:start-end) pointer via transcript_search(action=\"vcc_full\", session_id=\"")
                .append(resolved.sessionId()).append("\", chain=<n>, offset=<start>, limit=<end-start+1>).\n\n");

        for (int i = fromIdx; i <= toIdx; i++) {
            ViewOrientedConversationCompiler.CompiledConversation c = chains.get(i);
            String label = vccChainLabel(resolved.sessionId(), i + 1, chains.size());
            if (chains.size() > 1) {
                out.append("=== Chain ").append(i + 1).append('/').append(chains.size())
                        .append(" (").append(label).append(", ").append(c.totalLines()).append(" full lines) ===\n");
            }
            out.append(c.uiView(label, truncate, truncateUser)).append("\n\n");
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", resolved.sessionId());
        meta.put("source", resolved.sourceKind());
        meta.put("chains", chains.size());
        return ToolResult.success("transcript_search: vcc_ui", out.toString().stripTrailing(), meta);
    }

    private ToolResult vccFullView(JsonNode params, ToolContext context) {
        ResolvedVccSession resolved;
        try {
            resolved = resolveVccSession(params, context);
        } catch (IllegalArgumentException | IOException e) {
            return ToolResult.error(e.getMessage());
        }
        if (resolved.chains().isEmpty()) {
            return ToolResult.success("transcript_search: vcc_full",
                    "Session " + resolved.sessionId() + " has no compiled conversation content.",
                    Map.of("sessionId", resolved.sessionId(), "totalLines", 0));
        }

        List<ViewOrientedConversationCompiler.CompiledConversation> chains = resolved.chains();
        int requestedChain = params.path("chain").asInt(chains.size());
        if (requestedChain < 1 || requestedChain > chains.size()) {
            return ToolResult.error("Requested chain " + requestedChain
                    + " out of range (1.." + chains.size() + ").");
        }

        ViewOrientedConversationCompiler.CompiledConversation compiled = chains.get(requestedChain - 1);
        int total = compiled.totalLines();
        int offset = Math.max(1, params.path("offset").asInt(1));
        int limit = Math.max(1, Math.min(2000, params.path("limit").asInt(200)));
        int endLine = Math.min(total, offset + limit - 1);

        String slice = offset > total ? "" : compiled.sliceFullView(offset, endLine);
        boolean more = endLine < total;

        StringBuilder out = new StringBuilder();
        out.append("VCC Full View — session=").append(resolved.sessionId())
                .append(" chain=").append(requestedChain).append('/').append(chains.size())
                .append(" lines=").append(offset).append('-').append(endLine).append('/').append(total).append('\n');
        out.append(slice);
        if (more) {
            out.append("\n... (continued: transcript_search action=\"vcc_full\" session_id=\"")
                    .append(resolved.sessionId()).append("\" chain=").append(requestedChain)
                    .append(" offset=").append(endLine + 1).append(" limit=").append(limit).append(')');
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", resolved.sessionId());
        meta.put("chain", requestedChain);
        meta.put("chains", chains.size());
        meta.put("offset", offset);
        meta.put("endLine", endLine);
        meta.put("totalLines", total);
        meta.put("truncated", more);
        meta.put("nextOffset", more ? endLine + 1 : null);
        return ToolResult.success("transcript_search: vcc_full", out.toString(), meta);
    }

    private ToolResult vccAdaptiveGrep(JsonNode params, ToolContext context) {
        String patternStr = params.path("pattern").asText("");
        if (patternStr.isEmpty()) {
            patternStr = params.path("query").asText("");
        }
        if (patternStr.isBlank()) {
            return ToolResult.error("pattern is required for 'vcc_grep'.");
        }
        boolean literal = params.path("literal").asBoolean(false);
        boolean caseSensitive = params.path("case_sensitive").asBoolean(false);
        int flags = caseSensitive ? 0 : (Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        Pattern regex;
        try {
            regex = Pattern.compile(literal ? Pattern.quote(patternStr) : patternStr, flags);
        } catch (PatternSyntaxException e) {
            return ToolResult.error("Invalid regex pattern: " + e.getMessage());
        }

        ResolvedVccSession resolved;
        try {
            resolved = resolveVccSession(params, context);
        } catch (IllegalArgumentException | IOException e) {
            return ToolResult.error(e.getMessage());
        }
        if (resolved.chains().isEmpty()) {
            return ToolResult.success("transcript_search: vcc_grep",
                    "No matches in session " + resolved.sessionId() + ".",
                    Map.of("sessionId", resolved.sessionId(), "matches", 0));
        }

        String modality = params.path("modality").asText("index").trim().toLowerCase(Locale.ROOT);
        boolean documentModality = "document".equals(modality) || "adaptive".equals(modality);
        int requestedChain = params.path("chain").asInt(0);

        List<ViewOrientedConversationCompiler.CompiledConversation> chains = resolved.chains();
        int fromIdx = 0;
        int toIdx = chains.size() - 1;
        if (requestedChain > 0) {
            if (requestedChain > chains.size()) {
                return ToolResult.error("Requested chain " + requestedChain
                        + " exceeds available chains (" + chains.size() + ").");
            }
            fromIdx = requestedChain - 1;
            toIdx = requestedChain - 1;
        }

        StringBuilder out = new StringBuilder();
        int totalBlocks = 0;
        for (int i = fromIdx; i <= toIdx; i++) {
            ViewOrientedConversationCompiler.CompiledConversation c = chains.get(i);
            int matched = c.adaptiveMatches(regex).size();
            if (matched == 0) continue;
            totalBlocks += matched;
            String label = vccChainLabel(resolved.sessionId(), i + 1, chains.size());
            String view = documentModality
                    ? c.adaptiveView(regex, label)
                    : c.transposedView(regex, label, false);
            if (!out.isEmpty()) out.append("\n\n");
            if (chains.size() > 1) {
                out.append("=== Chain ").append(i + 1).append('/').append(chains.size())
                        .append(" (").append(label).append(") ===\n");
            }
            out.append(view);
        }

        if (totalBlocks == 0) {
            return ToolResult.success("transcript_search: vcc_grep",
                    "No VCC blocks matched /" + patternStr + "/ in session " + resolved.sessionId() + ".",
                    Map.of("sessionId", resolved.sessionId(), "matches", 0, "modality", documentModality ? "document" : "index"));
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", resolved.sessionId());
        meta.put("chains", chains.size());
        meta.put("matches", totalBlocks);
        meta.put("modality", documentModality ? "document" : "index");
        return ToolResult.success("transcript_search: vcc_grep", out.toString(), meta);
    }
}
