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

package ai.kompile.cli.main.chat;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.mcp.McpSseClient;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.ChronologicalMemoryTimeline;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.incidents.IncidentStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Memory component for the chat REPL that provides cross-conversation
 * context through three layers:
 * <ol>
 *   <li><b>Persistent MEMORY.md</b> - Markdown files loaded at session start,
 *       containing stable facts, decisions, patterns, and preferences.
 *       Stored at {@code ~/.kompile/memory/MEMORY.md} (global) and
 *       {@code .kompile/memory/MEMORY.md} (project-level).</li>
 *   <li><b>Transcript search</b> - Keyword search across previous conversation
 *       transcripts in {@code ~/.kompile/conversations/}.</li>
 *   <li><b>RAG search</b> - Semantic/keyword search across indexed documents
 *       via the kompile-app vector store.</li>
 * </ol>
 * <p>
 * This mirrors how tools like Claude Code (MEMORY.md), Codex (AGENTS.md + SQLite),
 * and Windsurf (auto-memories) provide long-term context across sessions.
 */
public class ChatMemory {

    private static final int MAX_TRANSCRIPT_SNIPPETS = 5;
    private static final int MAX_SNIPPET_LINES = 8;
    private static final int MAX_RAG_RESULTS = 3;
    /**
     * The whole envelope. Incidents (1800) and the selected MEMORY.md indexes
     * ({@link MemoryTool#loadMemoryForContext}, 4000) fit inside it, so its cut only
     * ever trims retrieval.
     */
    private static final int MAX_MEMORY_CONTEXT_CHARS = 6000;
    /** Tighter memory envelope for single-tenant local models (e.g. small 1B-8B GGUFs). */
    public static final int LOCAL_MODEL_MEMORY_CONTEXT_CHARS = 2000;
    private static final int MAX_INCIDENT_CONTEXT_CHARS = 1800;
    /** Below this, retrieval would deliver only a fragment of its top snippet. */
    private static final int MIN_RETRIEVAL_ROOM = 500;
    // Scoring is a full pass over every cached turn per keyword, so a pasted
    // log with hundreds of distinct words stalled the turn for tens of seconds.
    // The longest words are the most distinctive; the rest add cost, not recall.
    static final int MAX_QUERY_KEYWORDS = 24;
    /** Hard bounds on in-heap transcript cache so parallel chat JVMs do not retain hundreds of MiB. */
    static final int MAX_CACHED_TRANSCRIPT_SESSIONS = 64;
    static final int MAX_CACHED_TRANSCRIPT_CHARS = 4_000_000;
    static final int MAX_CACHED_TURN_CHARS = 16_384;
    /** Bound inline Turn-1 transcript refresh so huge ~/.kompile/conversations trees never stall chat startup. */
    static final long DEFAULT_REFRESH_BUDGET_MS = 1_500L;
    /** Skip parsing individual multi-MiB transcripts inline during Turn-1 enrichment; use transcript_search for deep dives. */
    static final long MAX_TRANSCRIPT_SCAN_BYTES = 4L * 1024 * 1024;

    private final McpSseClient mcpClient; // may be null in local mode
    private final ObjectMapper objectMapper;
    private final String currentSessionId;
    private final Path conversationsDir;
    private final Path workDir;

    private boolean enabled;
    private boolean persistentMemoryEnabled;
    private boolean transcriptSearchEnabled;
    private boolean ragSearchEnabled;

    // Cached persistent memory content, reloaded when a MEMORY.md index changes on disk
    private String persistentMemoryContent;
    private String persistentMemoryStamp;

    // Cached transcript index: maps session IDs to their parsed turns. A refresh
    // swaps in a new map, so readers never see a half-built one.
    private volatile Map<String, List<ChatHistory.Turn>> transcriptCache;
    // Size and mtime each cached transcript was parsed at; unchanged files are reused.
    private Map<String, FileStamp> transcriptStamps = Map.of();
    private long lastCacheRefresh;
    private static final long CACHE_TTL_MS = 60_000; // 1 minute

    public ChatMemory(McpSseClient mcpClient, String currentSessionId, boolean enabled) {
        this(mcpClient, currentSessionId, enabled,
                Paths.get(System.getProperty("user.dir")));
    }

    /**
     * Create memory scoped to the same project directory as the owning chat session.
     * Headless chat cannot rely on {@code user.dir} because its working directory is
     * commonly supplied with a CLI option.
     */
    public ChatMemory(McpSseClient mcpClient, String currentSessionId, boolean enabled,
                      Path workDir) {
        this.mcpClient = mcpClient;
        this.objectMapper = mcpClient != null ? mcpClient.getObjectMapper() : JsonUtils.standardMapper();
        this.currentSessionId = currentSessionId;
        this.conversationsDir = KompileHome.homeDirectory().toPath().resolve("conversations");
        this.workDir = (workDir == null
                ? Paths.get(System.getProperty("user.dir")) : workDir)
                .toAbsolutePath().normalize();
        this.enabled = enabled;
        this.persistentMemoryEnabled = true;
        this.transcriptSearchEnabled = true;
        this.ragSearchEnabled = mcpClient != null; // only if server connected

        // Load persistent memory at construction
        reloadPersistentMemory();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isPersistentMemoryEnabled() {
        return persistentMemoryEnabled;
    }

    public void setPersistentMemoryEnabled(boolean persistentMemoryEnabled) {
        this.persistentMemoryEnabled = persistentMemoryEnabled;
    }

    /**
     * Reloads the persistent MEMORY.md files from disk.
     */
    public void reloadPersistentMemory() {
        this.persistentMemoryStamp = persistentMemoryStamp();
        this.persistentMemoryContent = MemoryTool.loadMemoryForContext(workDir);
    }

    /** A memory saved mid-session must reach the next turn, not the next session. */
    private void reloadPersistentMemoryIfChanged() {
        if (!Objects.equals(persistentMemoryStamp, persistentMemoryStamp())) {
            reloadPersistentMemory();
        }
    }

    private String persistentMemoryStamp() {
        StringBuilder stamp = new StringBuilder();
        for (Path index : MemoryTool.memoryIndexFiles(workDir)) {
            try {
                BasicFileAttributes attributes = Files.readAttributes(index, BasicFileAttributes.class);
                stamp.append(attributes.size()).append('@').append(attributes.lastModifiedTime().toMillis());
            } catch (IOException missing) {
                stamp.append('-');
            }
            stamp.append('|');
        }
        return stamp.toString();
    }

    public boolean isTranscriptSearchEnabled() {
        return transcriptSearchEnabled;
    }

    public void setTranscriptSearchEnabled(boolean transcriptSearchEnabled) {
        this.transcriptSearchEnabled = transcriptSearchEnabled;
    }

    public boolean isRagSearchEnabled() {
        return ragSearchEnabled;
    }

    public void setRagSearchEnabled(boolean ragSearchEnabled) {
        this.ragSearchEnabled = ragSearchEnabled;
    }

    /**
     * Returns the persistent MEMORY.md content for injection into the system
     * prompt at session start. This is always injected regardless of query.
     */
    public String getPersistentMemoryContent() {
        if (!enabled || !persistentMemoryEnabled) {
            return null;
        }
        return persistentMemoryContent;
    }

    /**
     * Builds the memory context block used for a turn: stable persistent memory,
     * relevant previous transcripts, and (when connected) RAG results.
     */
    public String buildMemoryContext(String query) {
        return buildMemoryContext(query, MAX_MEMORY_CONTEXT_CHARS);
    }

    /**
     * Builds the memory context block bounded to at most {@code maxContextChars}.
     * Callers serving compact local models pass {@link #LOCAL_MODEL_MEMORY_CONTEXT_CHARS}
     * so Turn-1 prompts are not flooded with multi-thousand-character boilerplate.
     */
    public String buildMemoryContext(String query, int maxContextChars) {
        if (!enabled || maxContextChars <= 0) {
            return null;
        }
        boolean compactBudget = maxContextChars < MAX_MEMORY_CONTEXT_CHARS;
        int effectiveBudget = Math.min(maxContextChars, MAX_MEMORY_CONTEXT_CHARS);
        int incidentBudget = Math.min(MAX_INCIDENT_CONTEXT_CHARS, effectiveBudget / 3);

        StringBuilder context = new StringBuilder();

        // Reserve a bounded leading block so long MEMORY.md content cannot hide relevant incidents.
        // Uses the existing memory controls; never launches a model or executes linked checks.
        if (persistentMemoryEnabled && incidentBudget > 0) {
            context.append(new IncidentStore(workDir).context(query, null, incidentBudget));
        }

        // 1. Stable project/global memory, already selected to its own budget so the
        // envelope cut below never reaches it: a cut here hid every memory past the
        // first few index lines.
        if (persistentMemoryEnabled) {
            reloadPersistentMemoryIfChanged();
        }
        if (persistentMemoryEnabled && persistentMemoryContent != null
                && !persistentMemoryContent.isBlank()) {
            context.append("[Persistent memory]\n");
            context.append(persistentMemoryContent);
            context.append("\n");
        }
        String taskMemory = persistentMemoryEnabled ? MemoryTool.taskMemoryContext(workDir, query) : "";
        context.append(taskMemory);
        int contextLimit = compactBudget ? effectiveBudget : MAX_MEMORY_CONTEXT_CHARS + taskMemory.length();
        int retrievalRoom = compactBudget ? Math.min(MIN_RETRIEVAL_ROOM, effectiveBudget / 4) : MIN_RETRIEVAL_ROOM;
        int retrievalLimit = Math.max(0, contextLimit - retrievalRoom);

        // 1b. Chronological timeline / temporal-range shards when the prompt asks a temporal question.
        if (persistentMemoryEnabled && context.length() < retrievalLimit
                && ChronologicalMemoryTimeline.hasTemporalCue(query)) {
            try {
                Path projectMemDir = workDir.resolve(".kompile").resolve("memory");
                int temporalBudget = Math.min(1800, Math.max(0, contextLimit - context.length() - 64));
                String temporal = temporalBudget >= 200
                        ? ChronologicalMemoryTimeline.selectTemporalShards(projectMemDir, query, temporalBudget)
                        : "";
                if (!temporal.isBlank()) {
                    context.append("[Chronological memory]\n").append(temporal).append("\n");
                }
            } catch (IOException ignored) {
                // Best-effort chronological enrichment; never fail a chat turn.
            }
        }

        // 2. Search previous conversation transcripts. Skipped once the leading
        // sections fill the budget: the result would be truncated away unseen.
        if (transcriptSearchEnabled && context.length() < retrievalLimit) {
            String transcriptContext = searchTranscripts(query);
            if (transcriptContext != null && !transcriptContext.isBlank()) {
                context.append("[Previous conversations]\n");
                context.append(transcriptContext);
                context.append("\n");
            }
        }

        // 3. Search RAG index for relevant documents
        if (ragSearchEnabled && mcpClient != null && context.length() < retrievalLimit) {
            String ragContext = searchRag(query);
            if (ragContext != null && !ragContext.isBlank()) {
                context.append("[Retrieved documents]\n");
                context.append(ragContext);
                context.append("\n");
            }
        }

        if (context.length() == 0) {
            return null;
        }

        // Truncate if too long
        String result = context.toString();
        if (result.length() > contextLimit) {
            result = result.substring(0, contextLimit) + "\n... (truncated)";
        }

        return result;
    }

    /**
     * Searches previous conversation transcripts for turns relevant to the query.
     * Uses keyword matching across all saved transcripts except the current one.
     */
    public String searchTranscripts(String query) {
        refreshCacheIfNeeded();
        Map<String, List<ChatHistory.Turn>> cache = transcriptCache;
        if (cache == null || cache.isEmpty()) {
            return null;
        }

        // Extract keywords from query (words >= 3 chars, lowercased)
        List<String> keywords = boundedKeywords(extractKeywords(query));
        if (keywords.isEmpty()) {
            return null;
        }

        // Score each turn across all transcripts
        List<ScoredSnippet> scored = new ArrayList<>();
        for (Map.Entry<String, List<ChatHistory.Turn>> entry : cache.entrySet()) {
            String sid = entry.getKey();
            if (sid.equals(currentSessionId)) {
                continue; // skip current conversation
            }

            List<ChatHistory.Turn> turns = entry.getValue();
            for (int i = 0; i < turns.size(); i++) {
                ChatHistory.Turn turn = turns.get(i);
                int score = scoreTurn(turn, keywords);
                if (score > 0) {
                    String turnText = stripInjectedWrappers(turn.content());
                    if (turnText.isEmpty()) {
                        continue;
                    }
                    // Build a snippet: include the turn and its context (adjacent turn)
                    StringBuilder snippet = new StringBuilder();
                    snippet.append("[").append(sid).append("]\n");

                    // Include the preceding user message if this is an assistant response
                    if (turn.role().equals("assistant") && i > 0) {
                        ChatHistory.Turn prev = turns.get(i - 1);
                        if (prev.role().equals("user")) {
                            String prevText = stripInjectedWrappers(prev.content());
                            if (!prevText.isEmpty()) {
                                snippet.append("> ").append(truncateLines(prevText, 2)).append("\n");
                            }
                        }
                    }

                    // The matching turn itself
                    if (turn.role().equals("user")) {
                        snippet.append("> ").append(truncateLines(turnText, MAX_SNIPPET_LINES)).append("\n");
                        // Include the following assistant response
                        if (i + 1 < turns.size() && turns.get(i + 1).role().equals("assistant")) {
                            String nextText = stripInjectedWrappers(turns.get(i + 1).content());
                            if (!nextText.isEmpty()) {
                                snippet.append(truncateLines(nextText, MAX_SNIPPET_LINES)).append("\n");
                            }
                        }
                    } else {
                        snippet.append(truncateLines(turnText, MAX_SNIPPET_LINES)).append("\n");
                    }

                    scored.add(new ScoredSnippet(sid, score, snippet.toString()));
                }
            }
        }

        if (scored.isEmpty()) {
            return null;
        }

        // Sort by score descending, keeping at most one top snippet per prior session
        scored.sort((a, b) -> Integer.compare(b.score, a.score));
        Set<String> seenSessions = new HashSet<>();
        List<String> selected = new ArrayList<>(MAX_TRANSCRIPT_SNIPPETS);
        for (ScoredSnippet snippet : scored) {
            if (!seenSessions.add(snippet.sessionId())) {
                continue;
            }
            selected.add(snippet.text());
            if (selected.size() >= MAX_TRANSCRIPT_SNIPPETS) {
                break;
            }
        }
        return selected.isEmpty() ? null : String.join("\n", selected);
    }

    /**
     * Searches the RAG index via MCP tools for documents relevant to the query.
     */
    public String searchRag(String query) {
        try {
            ObjectNode args = objectMapper.createObjectNode();
            args.put("query", query);
            args.put("maxResults", MAX_RAG_RESULTS);

            String rawResult = mcpClient.callTool("rag_query", args);
            JsonNode json = objectMapper.readTree(rawResult);

            JsonNode docs = json.path("retrieved_documents");
            if (!docs.isArray() || docs.isEmpty()) {
                return null;
            }

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < docs.size() && i < MAX_RAG_RESULTS; i++) {
                JsonNode doc = docs.get(i);
                String content;
                if (doc.isTextual()) {
                    content = doc.asText();
                } else {
                    content = doc.path("content").asText(doc.path("text").asText(""));
                }
                if (!content.isBlank()) {
                    sb.append("[doc ").append(i + 1).append("] ");
                    sb.append(truncateChars(content, 800));
                    sb.append("\n\n");
                }
            }

            return sb.length() > 0 ? sb.toString() : null;
        } catch (Exception e) {
            // RAG search is best-effort
            return null;
        }
    }

    /**
     * Explicit search command that returns formatted results for display.
     * Searches persistent memory, transcripts, and RAG.
     */
    public String search(String query) {
        StringBuilder results = new StringBuilder();

        // Search persistent memory files
        String memoryResults = searchPersistentMemory(query);
        if (memoryResults != null && !memoryResults.isBlank()) {
            results.append("── Persistent memory ──\n\n");
            results.append(memoryResults);
            results.append("\n");
        }

        // Search transcripts
        String transcriptResults = searchTranscripts(query);
        if (transcriptResults != null && !transcriptResults.isBlank()) {
            results.append("── Previous conversations ──\n\n");
            results.append(transcriptResults);
            results.append("\n");
        }

        // Search RAG
        if (mcpClient != null) {
            String ragResults = searchRag(query);
            if (ragResults != null && !ragResults.isBlank()) {
                results.append("── Retrieved documents ──\n\n");
                results.append(ragResults);
            }
        }

        if (results.length() == 0) {
            return "No results found for: " + query;
        }

        return results.toString();
    }

    /**
     * Searches persistent memory files (MEMORY.md and topic files) for
     * lines matching the query.
     */
    private String searchPersistentMemory(String query) {
        String queryLower = query.toLowerCase();
        StringBuilder sb = new StringBuilder();

        // Search project memory
        Path projectDir = workDir.resolve(".kompile").resolve("memory");
        searchMemoryDir(projectDir, queryLower, "project", sb);

        // Search global memory
        Path globalDir = KompileHome.homeDirectory().toPath().resolve("memory");
        searchMemoryDir(globalDir, queryLower, "global", sb);

        return sb.length() > 0 ? sb.toString() : null;
    }

    private void searchMemoryDir(Path dir, String queryLower, String scope, StringBuilder sb) {
        if (!Files.exists(dir)) return;

        try (var files = Files.list(dir)) {
            for (Path f : files.filter(p -> !Files.isDirectory(p)).toList()) {
                try {
                    String content = Files.readString(f, StandardCharsets.UTF_8);
                    String[] lines = content.split("\n");
                    for (int i = 0; i < lines.length; i++) {
                        if (lines[i].toLowerCase().contains(queryLower)) {
                            sb.append("[").append(scope).append("/").append(f.getFileName()).append(":").append(i + 1).append("] ");
                            sb.append(lines[i].trim()).append("\n");
                        }
                    }
                } catch (IOException e) {
                    // skip
                }
            }
        } catch (IOException e) {
            // skip
        }
    }

    /**
     * Returns a status summary of the memory component.
     */
    public String getStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("Memory:              ").append(enabled ? "enabled" : "disabled").append("\n");
        sb.append("  Persistent (MEMORY.md): ").append(persistentMemoryEnabled ? "on" : "off");
        if (persistentMemoryContent != null) {
            int lines = persistentMemoryContent.split("\n").length;
            sb.append(" (").append(lines).append(" lines loaded)");
        }
        sb.append("\n");

        // Show persistent memory file details
        sb.append(MemoryTool.getMemoryStatus(workDir));

        sb.append("  Transcript search: ").append(transcriptSearchEnabled ? "on" : "off").append("\n");
        sb.append("  RAG search:        ").append(ragSearchEnabled ? "on" : "off").append("\n");

        // Count available transcripts
        refreshCacheIfNeeded();
        Map<String, List<ChatHistory.Turn>> cache = transcriptCache;
        int totalTranscripts = cache != null ? cache.size() : 0;
        int totalTurns = 0;
        if (cache != null) {
            for (List<ChatHistory.Turn> turns : cache.values()) {
                totalTurns += turns.size();
            }
        }
        sb.append("  Transcripts:       ").append(totalTranscripts).append(" conversations, ").append(totalTurns).append(" turns\n");

        // Get document count from RAG (server mode only)
        if (mcpClient != null) {
            try {
                String result = mcpClient.callTool("get_document_count", (JsonNode) null);
                JsonNode json = objectMapper.readTree(result);
                int docCount = json.path("documentCount").asInt(json.path("count").asInt(-1));
                if (docCount >= 0) {
                    sb.append("  RAG documents:     ").append(docCount).append(" indexed\n");
                }
            } catch (Exception e) {
                sb.append("  RAG documents:     (unavailable)\n");
            }
        }

        return sb.toString();
    }

    // ========================================================================
    // Internal helpers
    // ========================================================================

    private synchronized void refreshCacheIfNeeded() {
        refreshCacheIfNeeded(MAX_CACHED_TRANSCRIPT_SESSIONS, MAX_CACHED_TRANSCRIPT_CHARS,
                MAX_CACHED_TURN_CHARS, DEFAULT_REFRESH_BUDGET_MS);
    }

    synchronized void refreshCacheIfNeeded(int maxSessions, int maxTotalChars, int maxTurnChars) {
        refreshCacheIfNeeded(maxSessions, maxTotalChars, maxTurnChars, DEFAULT_REFRESH_BUDGET_MS);
    }

    synchronized void refreshCacheIfNeeded(int maxSessions, int maxTotalChars, int maxTurnChars,
                                           long budgetMillis) {
        long now = System.currentTimeMillis();
        if (transcriptCache != null && (now - lastCacheRefresh) < CACHE_TTL_MS) {
            return;
        }
        lastCacheRefresh = now;

        long startNanos = System.nanoTime();
        long totalDeadlineNanos = budgetMillis > 0
                ? startNanos + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(budgetMillis)
                : Long.MAX_VALUE;
        // Reserve half of the budget for parsing the newest transcripts so directory
        // enumeration on a huge ~/.kompile/conversations tree cannot consume the whole turn.
        long scanDeadlineNanos = budgetMillis > 0
                ? startNanos + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.max(1L, budgetMillis / 2L))
                : Long.MAX_VALUE;

        // Re-parse only transcripts whose size or mtime moved, keeping only the
        // most recently updated sessions within a strict heap character budget.
        Map<String, List<ChatHistory.Turn>> previous = transcriptCache == null ? Map.of() : transcriptCache;
        Map<String, FileStamp> previousStamps = transcriptStamps;
        Map<String, List<ChatHistory.Turn>> refreshed = new LinkedHashMap<>();
        Map<String, FileStamp> stamps = new HashMap<>();
        if (Files.exists(conversationsDir)) {
            List<TranscriptFileCandidate> candidates = new ArrayList<>();
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(conversationsDir)) {
                int inspected = 0;
                for (Path p : files) {
                    if ((++inspected & 63) == 0 && System.nanoTime() >= scanDeadlineNanos) {
                        break;
                    }
                    Path fileNamePath = p.getFileName();
                    if (fileNamePath == null) continue;
                    String fileName = fileNamePath.toString();
                    if (!fileName.endsWith(".txt")) continue;
                    String sid = fileName.substring(0, fileName.length() - 4);
                    if (sid.equals(currentSessionId)) {
                        continue;
                    }
                    try {
                        BasicFileAttributes attributes = Files.readAttributes(p, BasicFileAttributes.class);
                        if (!attributes.isRegularFile() || attributes.size() > MAX_TRANSCRIPT_SCAN_BYTES) {
                            continue;
                        }
                        FileStamp stamp = new FileStamp(attributes.size(),
                                attributes.lastModifiedTime().toMillis());
                        candidates.add(new TranscriptFileCandidate(sid, stamp));
                    } catch (Exception ignored) {
                        // Skip unreadable transcripts
                    }
                }
            } catch (IOException e) {
                // Best effort
            }

            candidates.sort(Comparator.comparingLong((TranscriptFileCandidate c) -> c.stamp().modifiedMillis())
                    .reversed()
                    .thenComparing(TranscriptFileCandidate::sessionId));

            int cachedChars = 0;
            for (TranscriptFileCandidate candidate : candidates) {
                if (refreshed.size() >= maxSessions || cachedChars >= maxTotalChars) {
                    break;
                }
                if (System.nanoTime() >= totalDeadlineNanos) {
                    break;
                }
                String sid = candidate.sessionId();
                FileStamp stamp = candidate.stamp();
                try {
                    List<ChatHistory.Turn> turns;
                    if (stamp.equals(previousStamps.get(sid)) && previous.containsKey(sid)) {
                        turns = previous.get(sid);
                    } else {
                        turns = boundTurns(new ChatHistory(sid).readTurns(), maxTurnChars);
                    }
                    if (turns.isEmpty()) {
                        continue;
                    }
                    int sessionChars = totalTurnChars(turns);
                    if (!refreshed.isEmpty() && cachedChars + sessionChars > maxTotalChars) {
                        continue;
                    }
                    if (cachedChars + sessionChars > maxTotalChars) {
                        turns = trimTurnsToBudget(turns, maxTotalChars - cachedChars);
                        if (turns.isEmpty()) {
                            continue;
                        }
                        sessionChars = totalTurnChars(turns);
                    }
                    stamps.put(sid, stamp);
                    refreshed.put(sid, turns);
                    cachedChars += sessionChars;
                } catch (Exception ignored) {
                    // Skip unreadable transcripts
                }
            }
        }
        transcriptStamps = stamps;
        transcriptCache = refreshed;
    }

    int cachedSessionCount() {
        Map<String, List<ChatHistory.Turn>> cache = transcriptCache;
        return cache == null ? 0 : cache.size();
    }

    int cachedCharCount() {
        Map<String, List<ChatHistory.Turn>> cache = transcriptCache;
        if (cache == null) return 0;
        int total = 0;
        for (List<ChatHistory.Turn> turns : cache.values()) {
            total += totalTurnChars(turns);
        }
        return total;
    }

    private static List<ChatHistory.Turn> boundTurns(List<ChatHistory.Turn> rawTurns, int maxTurnChars) {
        if (rawTurns == null || rawTurns.isEmpty()) {
            return List.of();
        }
        List<ChatHistory.Turn> bounded = new ArrayList<>(rawTurns.size());
        for (ChatHistory.Turn turn : rawTurns) {
            String content = turn.content();
            if (content != null && content.length() > maxTurnChars) {
                bounded.add(new ChatHistory.Turn(turn.role(), content.substring(0, maxTurnChars)));
            } else {
                bounded.add(turn);
            }
        }
        return bounded;
    }

    private static List<ChatHistory.Turn> trimTurnsToBudget(List<ChatHistory.Turn> turns, int remainingChars) {
        if (remainingChars <= 0 || turns.isEmpty()) {
            return List.of();
        }
        // Keep the most recent turns that fit inside the remaining budget.
        ArrayDeque<ChatHistory.Turn> kept = new ArrayDeque<>();
        int used = 0;
        for (int i = turns.size() - 1; i >= 0; i--) {
            ChatHistory.Turn turn = turns.get(i);
            String content = turn.content();
            int len = content == null ? 0 : content.length();
            if (used + len <= remainingChars) {
                kept.addFirst(turn);
                used += len;
            } else if (kept.isEmpty() && content != null) {
                kept.addFirst(new ChatHistory.Turn(turn.role(), content.substring(0, remainingChars)));
                break;
            } else {
                break;
            }
        }
        return new ArrayList<>(kept);
    }

    private static int totalTurnChars(List<ChatHistory.Turn> turns) {
        int total = 0;
        for (ChatHistory.Turn turn : turns) {
            String content = turn.content();
            if (content != null) {
                total += content.length();
            }
        }
        return total;
    }

    /**
     * Extracts search keywords from a query string.
     * Filters out common stop words and short words.
     */
    static Set<String> extractKeywords(String query) {
        Set<String> stopWords = Set.of(
                "the", "and", "for", "are", "but", "not", "you", "all",
                "can", "had", "her", "was", "one", "our", "out", "has",
                "what", "when", "how", "who", "which", "where", "why",
                "this", "that", "with", "from", "they", "been", "have",
                "will", "would", "could", "should", "does", "did", "about",
                "into", "than", "then", "them", "these", "those", "some",
                "just", "also", "more", "other", "very", "much", "such"
        );

        return Arrays.stream(query.toLowerCase().split("[\\s,;.!?()\\[\\]{}\"']+"))
                .filter(w -> w.length() >= 3)
                .filter(w -> !stopWords.contains(w))
                .collect(Collectors.toSet());
    }

    /** The {@link #MAX_QUERY_KEYWORDS} longest keywords, longest first. */
    static List<String> boundedKeywords(Set<String> keywords) {
        return keywords.stream()
                .sorted(Comparator.comparingInt(String::length).reversed()
                        .thenComparing(Comparator.naturalOrder()))
                .limit(MAX_QUERY_KEYWORDS)
                .toList();
    }

    /**
     * Removes injected {@code <memory_context>} and {@code <kompile_reminders>} wrapper blocks
     * (including unterminated blocks truncated at {@link #MAX_CACHED_TURN_CHARS}) so transcript
     * keyword scoring and snippets operate only on real conversation content.
     */
    static String stripInjectedWrappers(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String stripped = stripXmlBlockOrTail(text, "<memory_context>", "</memory_context>");
        stripped = ReminderManager.stripReminderBlock(stripped);
        stripped = stripXmlBlockOrTail(stripped, "<memory_context>", "</memory_context>");
        return stripped.trim();
    }

    private static String stripXmlBlockOrTail(String text, String openTag, String closeTag) {
        String current = text;
        while (true) {
            int start = current.indexOf(openTag);
            if (start < 0) {
                return current;
            }
            int end = current.indexOf(closeTag, start + openTag.length());
            if (end < 0) {
                return current.substring(0, start);
            }
            current = current.substring(0, start) + current.substring(end + closeTag.length());
        }
    }

    /**
     * Scores a turn based on keyword matches without allocating a lowercased copy
     * of the entire turn payload.
     */
    private int scoreTurn(ChatHistory.Turn turn, List<String> keywords) {
        String raw = turn.content();
        if (raw == null || raw.isEmpty()) {
            return 0;
        }
        String text = stripInjectedWrappers(raw);
        if (text.isEmpty()) {
            return 0;
        }
        int score = 0;
        for (String keyword : keywords) {
            int first = indexOfIgnoreCase(text, keyword, 0);
            if (first >= 0) {
                score++;
                // Bonus for exact word match (not just substring)
                if (containsWord(text, keyword, first)) {
                    score++;
                }
            }
        }
        return score;
    }

    /**
     * Whole-word occurrence of {@code word} at or after {@code from}, with the
     * same word characters as regex {@code \b}. A {@code \b}-anchored regex
     * cannot use the literal search, so on a long turn that held the word only
     * as a substring it stepped through every character.
     */
    static boolean containsWord(String text, String word, int from) {
        for (int at = from; at >= 0; at = indexOfIgnoreCase(text, word, at + 1)) {
            int end = at + word.length();
            if ((at == 0 || !isWordChar(text.charAt(at - 1)))
                    && (end == text.length() || !isWordChar(text.charAt(end)))) {
                return true;
            }
        }
        return false;
    }

    static int indexOfIgnoreCase(String text, String needle, int fromIndex) {
        int needleLen = needle.length();
        int maxStart = text.length() - needleLen;
        if (needleLen == 0) {
            return Math.min(Math.max(0, fromIndex), text.length());
        }
        if (fromIndex > maxStart) {
            return -1;
        }
        char firstLower = Character.toLowerCase(needle.charAt(0));
        char firstUpper = Character.toUpperCase(needle.charAt(0));
        for (int i = Math.max(0, fromIndex); i <= maxStart; i++) {
            char c = text.charAt(i);
            if ((c == firstLower || c == firstUpper)
                    && text.regionMatches(true, i, needle, 0, needleLen)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isWordChar(char c) {
        return c == '_' || Character.isLetterOrDigit(c);
    }

    private static String truncateLines(String text, int maxLines) {
        String[] lines = text.split("\n");
        if (lines.length <= maxLines) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxLines; i++) {
            if (i > 0) sb.append("\n");
            sb.append(lines[i]);
        }
        sb.append("\n... (").append(lines.length - maxLines).append(" more lines)");
        return sb.toString();
    }

    private static String truncateChars(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...";
    }

    private record ScoredSnippet(String sessionId, int score, String text) {}

    private record FileStamp(long size, long modifiedMillis) {}

    private record TranscriptFileCandidate(String sessionId, FileStamp stamp) {}
}
