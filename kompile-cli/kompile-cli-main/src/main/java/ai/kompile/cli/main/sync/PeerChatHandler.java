/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.chat.aggregate.ChatTranscriptRetention;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionLiveState;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.SessionMetadata;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.ToolCallDetailView;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.ToolCallView;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Server-side federated chat handler for {@link PeerServer}.
 *
 * <p>Allows authenticated mTLS peers to list top-level chats, browse paginated rich transcripts
 * read-only (including thinking blocks, tool call cards, metadata, and live status), and export
 * turn history for local carry-over resume. Gated by {@code allowChats} (derived from
 * {@code allowSearch && searchableComponents.contains("transcripts")}).</p>
 */
public final class PeerChatHandler {

    public static final String OP_CHATS_LIST = "peer_chats_list";
    public static final String OP_CHAT_READ = "peer_chat_read";
    public static final String OP_CHAT_EXPORT = "peer_chat_export";

    private static final int DEFAULT_LIST_LIMIT = 50;
    private static final int MAX_LIST_LIMIT = 200;
    private static final int DEFAULT_READ_LIMIT = 100;
    private static final int MAX_READ_LIMIT = 500;
    private static final int MAX_EXPORT_CHARS = 8 * 1024 * 1024;
    private static final long LIVE_RECENCY_WINDOW_MS = 60_000L;

    private final Path kompileHome;
    private final boolean allowChats;
    private final KompileAdapter kompileAdapter;
    private final List<ChatSourceAdapter> extraAdapters;
    private final boolean useGlobalRegistry;

    public PeerChatHandler(Path kompileHome, boolean allowChats) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.allowChats = allowChats;
        this.kompileAdapter = new KompileAdapter(this.kompileHome.resolve("conversations"));
        this.extraAdapters = List.of();
        this.useGlobalRegistry = true;
    }

    /** Deterministic constructor for isolated tests without touching host vendor stores. */
    PeerChatHandler(Path kompileHome, boolean allowChats, List<ChatSourceAdapter> extraAdapters) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.allowChats = allowChats;
        this.kompileAdapter = new KompileAdapter(this.kompileHome.resolve("conversations"));
        this.extraAdapters = extraAdapters == null ? List.of() : List.copyOf(extraAdapters);
        this.useGlobalRegistry = false;
    }

    public static boolean isChatOp(String op) {
        return OP_CHATS_LIST.equals(op) || OP_CHAT_READ.equals(op) || OP_CHAT_EXPORT.equals(op);
    }

    public ObjectNode handle(JsonNode request) {
        int id = request.path("id").asInt();
        if (!allowChats) {
            return SyncProtocol.error(id,
                    "Remote chat browsing is disabled on this peer (enable search and expose transcripts).");
        }
        String op = request.path("op").asText("");
        try {
            return switch (op) {
                case OP_CHATS_LIST -> handleList(id, request);
                case OP_CHAT_READ -> handleRead(id, request);
                case OP_CHAT_EXPORT -> handleExport(id, request);
                default -> SyncProtocol.error(id, "Unsupported peer chat operation: " + op);
            };
        } catch (IllegalArgumentException bad) {
            return SyncProtocol.error(id, bad.getMessage());
        } catch (IOException io) {
            String msg = io.getMessage();
            return SyncProtocol.error(id, (msg == null || msg.isBlank()) ? "Peer chat operation failed." : msg);
        }
    }

    private ObjectNode handleList(int id, JsonNode request) {
        String sourceFilter = normalizeSourceFilter(request.path("source").asText(""));
        boolean includeNative = request.has("includeNative")
                ? request.path("includeNative").asBoolean(true)
                : true;
        String query = request.path("query").asText("").trim().toLowerCase(Locale.ROOT);
        String projectFilter = request.path("project").asText("").trim().toLowerCase(Locale.ROOT);
        int requestedLimit = request.path("limit").asInt(DEFAULT_LIST_LIMIT);
        int limit = requestedLimit <= 0 ? DEFAULT_LIST_LIMIT : Math.min(requestedLimit, MAX_LIST_LIMIT);

        List<ChatSourceAdapter> adapters = selectAdapters(sourceFilter, includeNative);
        List<ListedChat> collected = new ArrayList<>();
        Set<String> seenKeys = new LinkedHashSet<>();
        List<String> availableSources = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (ChatSourceAdapter adapter : adapters) {
            String adapterId = adapter.id();
            String displayName = displayNameFor(adapter);
            try {
                if (!KompileAdapter.ID.equals(adapterId)) {
                    var info = adapter.discover();
                    if (info == null || !info.available()) {
                        continue;
                    }
                }
                availableSources.add(adapterId);
                List<ChatSessionSummary> sessions = (query.isEmpty() && projectFilter.isEmpty())
                        ? adapter.list(limit * 2)
                        : adapter.list();
                if (sessions == null || sessions.isEmpty()) continue;
                for (ChatSessionSummary summary : sessions) {
                    if (summary == null || summary.sessionId() == null || summary.sessionId().isBlank()) continue;
                    if (summary.sessionId().startsWith("subagent-")) continue;
                    String key = adapterId + "\0" + summary.sessionId();
                    if (!seenKeys.add(key)) continue;
                    if (!matchesQuery(summary, displayName, query)) continue;
                    if (!matchesProject(summary.workingDirectory(), projectFilter)) continue;
                    collected.add(new ListedChat(adapter, displayName, summary));
                }
            } catch (Exception e) {
                warnings.add(adapterId + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            }
        }

        collected.sort(Comparator.comparingLong((ListedChat c) -> c.summary().lastModifiedMillis()).reversed()
                .thenComparing(c -> c.summary().sessionId()));

        int total = collected.size();
        int cap = Math.min(total, limit);
        long now = System.currentTimeMillis();

        ObjectNode res = SyncProtocol.ok(id);
        res.put("total", total);
        res.put("count", cap);
        ArrayNode sourcesArr = res.putArray("sources");
        for (String src : availableSources) sourcesArr.add(src);
        if (!warnings.isEmpty()) {
            ArrayNode warnArr = res.putArray("warnings");
            for (String w : warnings) warnArr.add(w);
        }
        ArrayNode chatsArr = res.putArray("chats");
        for (int i = 0; i < cap; i++) {
            ListedChat entry = collected.get(i);
            ChatSessionSummary s = entry.summary();
            ObjectNode item = chatsArr.addObject();
            item.put("sessionId", s.sessionId());
            item.put("source", entry.adapter().id());
            item.put("sourceDisplayName", entry.displayName());
            item.put("title", nonBlank(s.title(), s.sessionId()));
            if (s.agent() != null && !s.agent().isBlank()) item.put("agent", s.agent());
            item.put("messageCount", Math.max(0, s.messageCount()));
            item.put("lastModifiedMillis", s.lastModifiedMillis());
            if (s.workingDirectory() != null && !s.workingDirectory().isBlank()) {
                item.put("workingDirectory", s.workingDirectory());
                String projectName = basename(s.workingDirectory());
                if (!projectName.isBlank()) item.put("projectName", projectName);
            }
            if (s.model() != null && !s.model().isBlank()) item.put("model", s.model());
            if (s.provider() != null && !s.provider().isBlank()) item.put("provider", s.provider());
            if (s.thinkingLevel() != null && !s.thinkingLevel().isBlank()) item.put("thinkingLevel", s.thinkingLevel());

            LiveStatus live = resolveLiveStatus(entry.adapter(), s.sessionId(), now);
            item.put("liveActive", live.active());
            if (live.reason() != null && !live.reason().isBlank()) {
                item.put("activeReason", live.reason());
            }
        }
        return res;
    }

    private ObjectNode handleRead(int id, JsonNode request) throws IOException {
        String sessionId = validateSessionId(request.path("sessionId").asText(""));
        String source = normalizeSource(request.path("source").asText(KompileAdapter.ID));
        int requestedLimit = request.path("limit").asInt(DEFAULT_READ_LIMIT);
        int limit = requestedLimit <= 0 ? DEFAULT_READ_LIMIT : Math.min(requestedLimit, MAX_READ_LIMIT);
        Integer before = request.has("before") && !request.path("before").isNull()
                ? request.path("before").asInt()
                : null;
        String sinceFingerprint = request.path("sinceFingerprint").asText("").trim();

        ChatSourceAdapter adapter = resolveAdapter(source);
        if (KompileAdapter.ID.equals(source) && (sessionId.contains("/") || sessionId.contains("\\"))) {
            throw new IllegalArgumentException("Invalid Kompile session id.");
        }

        LiveStatus live = resolveLiveStatus(adapter, sessionId, System.currentTimeMillis());
        if (before == null && !sinceFingerprint.isEmpty()
                && live.token() != null && !live.token().isBlank()
                && sinceFingerprint.equals(live.token())) {
            ObjectNode unchanged = SyncProtocol.ok(id);
            unchanged.put("unchanged", true);
            unchanged.put("sessionId", sessionId);
            unchanged.put("source", adapter.id());
            unchanged.put("sourceDisplayName", displayNameFor(adapter));
            unchanged.put("externallyActive", live.active());
            if (live.reason() != null && !live.reason().isBlank()) {
                unchanged.put("activeReason", live.reason());
            }
            unchanged.put("fingerprint", live.token());
            return unchanged;
        }

        List<RichTurn> all = adapter.readRichTurns(sessionId);
        if (all == null) all = List.of();
        int total = all.size();
        int end = before != null ? Math.max(0, Math.min(before, total)) : total;
        int start = Math.max(0, end - limit);
        List<RichTurn> page = all.subList(start, end);
        boolean hasMore = start > 0;
        boolean tailStreaming = !page.isEmpty() && page.get(page.size() - 1).streaming();
        boolean externallyActive = live.active() || tailStreaming;
        String activeReason = live.reason();
        if (externallyActive && (activeReason == null || activeReason.isBlank())) {
            activeReason = KompileAdapter.ID.equals(adapter.id())
                    ? "Active on peer"
                    : "Updating in " + displayNameFor(adapter);
        }

        String title = safeResolveTitle(adapter, sessionId);
        String workingDirectory = safeResolveWorkingDirectory(adapter, sessionId);
        SessionMetadata meta = safeReadMetadata(adapter, sessionId);

        ObjectNode res = SyncProtocol.ok(id);
        res.put("sessionId", sessionId);
        res.put("source", adapter.id());
        res.put("sourceDisplayName", displayNameFor(adapter));
        res.put("title", nonBlank(title, sessionId));
        if (workingDirectory != null && !workingDirectory.isBlank()) {
            res.put("workingDirectory", workingDirectory);
            String projectName = basename(workingDirectory);
            if (!projectName.isBlank()) res.put("projectName", projectName);
        }
        res.put("totalTurns", total);
        res.put("startIndex", start);
        res.put("hasMore", hasMore);
        if (hasMore) {
            res.put("nextBefore", start);
        }
        res.put("externallyActive", externallyActive);
        if (activeReason != null && !activeReason.isBlank()) {
            res.put("activeReason", activeReason);
        }
        if (live.token() != null && !live.token().isBlank()) {
            res.put("fingerprint", live.token());
        }

        ObjectNode metaNode = res.putObject("metadata");
        metaNode.put("source", adapter.id());
        metaNode.put("sourceDisplayName", displayNameFor(adapter));
        if (meta.provider() != null && !meta.provider().isBlank()) metaNode.put("provider", meta.provider());
        if (meta.model() != null && !meta.model().isBlank()) metaNode.put("model", meta.model());
        if (meta.thinkingLevel() != null && !meta.thinkingLevel().isBlank()) metaNode.put("thinkingLevel", meta.thinkingLevel());
        if (meta.gitBranch() != null && !meta.gitBranch().isBlank()) metaNode.put("gitBranch", meta.gitBranch());
        String route = formatRoute(displayNameFor(adapter), meta);
        if (route != null) metaNode.put("route", route);

        ArrayNode turnsArr = res.putArray("turns");
        for (RichTurn turn : page) {
            ObjectNode t = turnsArr.addObject();
            t.put("role", turn.role() == null ? "assistant" : turn.role());
            t.put("content", turn.content() == null ? "" : turn.content());
            if (turn.thinking() != null && !turn.thinking().isBlank()) {
                t.put("thinking", turn.thinking());
            }
            if (turn.timestamp() != null) {
                t.put("timestamp", turn.timestamp().toString());
            }
            t.put("streaming", turn.streaming());
            ArrayNode tools = t.putArray("toolUses");
            if (turn.toolUses() != null) {
                for (ToolCallView tc : turn.toolUses()) {
                    if (tc == null) continue;
                    ObjectNode tcNode = tools.addObject();
                    if (tc.callId() != null) tcNode.put("callId", tc.callId());
                    if (tc.tool() != null) tcNode.put("tool", tc.tool());
                    if (tc.toolName() != null) tcNode.put("toolName", tc.toolName());
                    if (tc.input() != null) tcNode.put("input", tc.input());
                    if (tc.status() != null) tcNode.put("status", tc.status());
                    if (tc.ok() != null) tcNode.put("ok", tc.ok());
                    if (tc.textOffset() != null) tcNode.put("textOffset", tc.textOffset());
                    ToolCallDetailView detail = tc.detail();
                    if (detail != null) {
                        ObjectNode detailNode = tcNode.putObject("detail");
                        if (detail.displayName() != null) detailNode.put("displayName", detail.displayName());
                        if (detail.preview() != null) detailNode.put("preview", detail.preview());
                        if (detail.error() != null) detailNode.put("error", detail.error());
                    }
                }
            }
        }
        return res;
    }

    private ObjectNode handleExport(int id, JsonNode request) throws IOException {
        String sessionId = validateSessionId(request.path("sessionId").asText(""));
        String source = normalizeSource(request.path("source").asText(KompileAdapter.ID));
        ChatSourceAdapter adapter = resolveAdapter(source);
        if (KompileAdapter.ID.equals(source) && (sessionId.contains("/") || sessionId.contains("\\"))) {
            throw new IllegalArgumentException("Invalid Kompile session id.");
        }

        List<ChatTurn> allTurns = adapter.readTurns(sessionId);
        if (allTurns == null) allTurns = List.of();
        String title = safeResolveTitle(adapter, sessionId);
        String workingDirectory = safeResolveWorkingDirectory(adapter, sessionId);
        SessionMetadata meta = safeReadMetadata(adapter, sessionId);

        // Keep newest turns within MAX_EXPORT_CHARS so an oversized transcript cannot blow the frame budget.
        int startIndex = 0;
        int totalChars = 0;
        for (int i = allTurns.size() - 1; i >= 0; i--) {
            ChatTurn t = allTurns.get(i);
            int len = (t.content() == null ? 0 : t.content().length()) + 32;
            if (totalChars + len > MAX_EXPORT_CHARS && i < allTurns.size() - 1) {
                startIndex = i + 1;
                break;
            }
            totalChars += len;
        }
        List<ChatTurn> exported = allTurns.subList(startIndex, allTurns.size());

        ObjectNode res = SyncProtocol.ok(id);
        res.put("sessionId", sessionId);
        res.put("source", adapter.id());
        res.put("sourceDisplayName", displayNameFor(adapter));
        res.put("title", nonBlank(title, sessionId));
        if (workingDirectory != null && !workingDirectory.isBlank()) {
            res.put("workingDirectory", workingDirectory);
        }
        if (meta.provider() != null && !meta.provider().isBlank()) res.put("provider", meta.provider());
        if (meta.model() != null && !meta.model().isBlank()) res.put("model", meta.model());
        if (meta.thinkingLevel() != null && !meta.thinkingLevel().isBlank()) res.put("thinkingLevel", meta.thinkingLevel());
        res.put("totalTurns", allTurns.size());
        res.put("turnCount", exported.size());
        res.put("truncated", startIndex > 0);

        ArrayNode turnsArr = res.putArray("turns");
        for (ChatTurn turn : exported) {
            if (turn == null) continue;
            ObjectNode t = turnsArr.addObject();
            t.put("role", turn.role() == null ? "assistant" : turn.role());
            t.put("content", turn.content() == null ? "" : turn.content());
            if (turn.timestamp() != null) {
                t.put("timestamp", turn.timestamp().toString());
            }
        }
        return res;
    }

    private List<ChatSourceAdapter> selectAdapters(String sourceFilter, boolean includeNative) {
        Map<String, ChatSourceAdapter> ordered = new LinkedHashMap<>();
        ordered.put(KompileAdapter.ID, kompileAdapter);
        if (includeNative || (!sourceFilter.isEmpty() && !KompileAdapter.ID.equals(sourceFilter))) {
            if (useGlobalRegistry) {
                for (ChatSourceAdapter adapter : ChatSourceRegistry.getInstance().all()) {
                    if (adapter != null && !KompileAdapter.ID.equals(adapter.id())) {
                        ordered.putIfAbsent(adapter.id(), adapter);
                    }
                }
            } else {
                for (ChatSourceAdapter adapter : extraAdapters) {
                    if (adapter != null && !KompileAdapter.ID.equals(adapter.id())) {
                        ordered.putIfAbsent(adapter.id(), adapter);
                    }
                }
            }
        }
        if (!sourceFilter.isEmpty()) {
            ChatSourceAdapter matched = ordered.get(sourceFilter);
            return matched == null ? List.of() : List.of(matched);
        }
        return new ArrayList<>(ordered.values());
    }

    private ChatSourceAdapter resolveAdapter(String source) {
        if (KompileAdapter.ID.equals(source)) {
            return kompileAdapter;
        }
        if (useGlobalRegistry) {
            return ChatSourceRegistry.getInstance().find(source)
                    .orElseThrow(() -> new IllegalArgumentException("Unknown chat source: " + source));
        }
        for (ChatSourceAdapter adapter : extraAdapters) {
            if (adapter != null && source.equals(adapter.id())) {
                return adapter;
            }
        }
        throw new IllegalArgumentException("Unknown chat source: " + source);
    }

    private LiveStatus resolveLiveStatus(ChatSourceAdapter adapter, String sessionId, long now) {
        try {
            Optional<SessionLiveState> liveOpt = adapter.sessionLiveState(sessionId);
            if (liveOpt.isPresent()) {
                SessionLiveState live = liveOpt.get();
                boolean active = live.active()
                        || (live.lastModifiedMillis() > 0L && (now - live.lastModifiedMillis()) < LIVE_RECENCY_WINDOW_MS);
                String reason = live.activeReason();
                if (active && (reason == null || reason.isBlank())) {
                    reason = KompileAdapter.ID.equals(adapter.id())
                            ? "Active on peer"
                            : "Updating in " + displayNameFor(adapter);
                }
                return new LiveStatus(live.token(), active, reason);
            }
            if (KompileAdapter.ID.equals(adapter.id())
                    && ChatTranscriptRetention.isLiveCliSession(kompileAdapter.conversationsDirectory(), sessionId)) {
                return new LiveStatus("live", true, "CLI active on peer");
            }
        } catch (Exception ignored) {
            // Best-effort live check.
        }
        return new LiveStatus(null, false, null);
    }

    private static String safeResolveTitle(ChatSourceAdapter adapter, String sessionId) {
        try {
            return adapter.resolveTitle(sessionId);
        } catch (Exception ignored) {
            return sessionId;
        }
    }

    private static String safeResolveWorkingDirectory(ChatSourceAdapter adapter, String sessionId) {
        try {
            return adapter.resolveWorkingDirectory(sessionId)
                    .map(Path::toString)
                    .orElse(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static SessionMetadata safeReadMetadata(ChatSourceAdapter adapter, String sessionId) {
        try {
            return adapter.readMetadata(sessionId).orElse(SessionMetadata.EMPTY);
        } catch (Exception ignored) {
            return SessionMetadata.EMPTY;
        }
    }

    private static boolean matchesQuery(ChatSessionSummary summary, String displayName, String queryLower) {
        if (queryLower.isEmpty()) return true;
        return containsLower(summary.title(), queryLower)
                || containsLower(summary.sessionId(), queryLower)
                || containsLower(summary.workingDirectory(), queryLower)
                || containsLower(summary.model(), queryLower)
                || containsLower(summary.provider(), queryLower)
                || containsLower(summary.source(), queryLower)
                || containsLower(displayName, queryLower);
    }

    private static boolean matchesProject(String workingDirectory, String projectFilterLower) {
        if (projectFilterLower.isEmpty()) return true;
        if (workingDirectory == null || workingDirectory.isBlank()) return false;
        String lower = workingDirectory.toLowerCase(Locale.ROOT);
        return lower.contains(projectFilterLower)
                || basename(workingDirectory).toLowerCase(Locale.ROOT).contains(projectFilterLower);
    }

    private static boolean containsLower(String value, String needleLower) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needleLower);
    }

    private static String displayNameFor(ChatSourceAdapter adapter) {
        if (KompileAdapter.ID.equals(adapter.id())) return "Kompile";
        String dn = adapter.displayName();
        return (dn == null || dn.isBlank()) ? adapter.id() : dn;
    }

    private static String formatRoute(String displayName, SessionMetadata meta) {
        if (meta == null || meta.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        String prefix = nonBlank(displayName, meta.provider());
        if (prefix != null && !prefix.isBlank()) sb.append(prefix);
        if (meta.model() != null && !meta.model().isBlank()) {
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(meta.model().trim());
        }
        if (meta.thinkingLevel() != null && !meta.thinkingLevel().isBlank()) {
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(meta.thinkingLevel().trim());
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String validateSessionId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("sessionId is required.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 4096 || trimmed.contains("..")
                || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid sessionId.");
        }
        if (trimmed.startsWith("subagent-")) {
            throw new IllegalArgumentException("Select a top-level chat session.");
        }
        return trimmed;
    }

    private static String normalizeSourceFilter(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty() || "all".equals(trimmed)) return "";
        if (!trimmed.matches("[a-z][a-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("Invalid chat source: " + raw);
        }
        return trimmed;
    }

    private static String normalizeSource(String raw) {
        if (raw == null || raw.isBlank()) return KompileAdapter.ID;
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.matches("[a-z][a-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("Invalid chat source: " + raw);
        }
        return trimmed;
    }

    private static String nonBlank(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value.trim() : fallback;
    }

    private static String basename(String pathStr) {
        if (pathStr == null || pathStr.isBlank()) return "";
        String cleaned = pathStr.replace('\\', '/');
        while (cleaned.endsWith("/") && cleaned.length() > 1) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        int slash = cleaned.lastIndexOf('/');
        return slash >= 0 ? cleaned.substring(slash + 1) : cleaned;
    }

    private record ListedChat(ChatSourceAdapter adapter, String displayName, ChatSessionSummary summary) { }
    private record LiveStatus(String token, boolean active, String reason) { }
}
