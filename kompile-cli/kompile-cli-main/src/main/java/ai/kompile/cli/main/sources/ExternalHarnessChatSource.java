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
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Read-only {@link HarnessSource} wrapping any external CLI harness {@link ChatSourceAdapter}
 * (Claude Code, Codex, Gemini, OpenCode, Antigravity, Pi, Cursor, etc.) as a unified
 * {@link HarnessComponent#TRANSCRIPTS} source.
 */
public final class ExternalHarnessChatSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_SEARCH_SESSIONS = 150;

    private final String id;
    private final ChatSourceAdapter adapter;

    public ExternalHarnessChatSource(String id, ChatSourceAdapter adapter) {
        this.id = id;
        this.adapter = adapter;
    }

    public ChatSourceAdapter adapter() {
        return adapter;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String type() {
        return HarnessSourceConfig.TYPE_EXTERNAL_HARNESS;
    }

    @Override
    public Set<HarnessComponent> supportedComponents() {
        return EnumSet.of(HarnessComponent.TRANSCRIPTS);
    }

    @Override
    public boolean isReadable() {
        return true;
    }

    @Override
    public boolean isWritable() {
        return false;
    }

    @Override
    public List<SourceItem> list(HarnessComponent component, String prefix) throws IOException {
        if (component != HarnessComponent.TRANSCRIPTS) {
            return List.of();
        }
        String cleanPrefix = prefix == null ? "" : prefix.trim();
        List<SourceItem> out = new ArrayList<>();
        for (ChatSessionSummary s : adapter.list()) {
            String sid = s.sessionId();
            if (sid == null || sid.isBlank()) continue;
            if (!cleanPrefix.isEmpty() && !sid.startsWith(cleanPrefix)) continue;
            out.add(new SourceItem(
                    id,
                    type(),
                    HarnessComponent.TRANSCRIPTS,
                    sid,
                    s.messageCount(),
                    Instant.ofEpochMilli(Math.max(0L, s.lastModifiedMillis())),
                    "",
                    adapter.id()));
        }
        return out;
    }

    @Override
    public List<SourceHit> search(String query, Set<HarnessComponent> requested, int limit) throws IOException {
        if (!requested.contains(HarnessComponent.TRANSCRIPTS) || query == null || query.isBlank()) {
            return List.of();
        }
        List<String> tokens = SourceTextSupport.tokenizeQuery(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        int cap = limit <= 0 ? 20 : limit;
        List<SourceHit> hits = new ArrayList<>();
        List<ChatSessionSummary> sessions = adapter.list(MAX_SEARCH_SESSIONS);
        for (ChatSessionSummary s : sessions) {
            String rendered = renderTranscript(s, adapter.readTurns(s.sessionId()));
            SourceTextSupport.Match m = SourceTextSupport.matchText(
                    s.title() != null ? s.title() : s.sessionId(), rendered, query, tokens);
            if (m != null) {
                hits.add(new SourceHit(
                        id,
                        type(),
                        HarnessComponent.TRANSCRIPTS,
                        s.sessionId(),
                        s.title() != null && !s.title().isBlank() ? s.title() : s.sessionId(),
                        m.snippet(),
                        m.line(),
                        m.score(),
                        adapter.id()));
            }
        }
        hits.sort(Comparator.comparingDouble(SourceHit::score).reversed().thenComparing(SourceHit::path));
        return hits.size() > cap ? hits.subList(0, cap) : hits;
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        if (component != HarnessComponent.TRANSCRIPTS) {
            throw new IllegalArgumentException("External harness source '" + id + "' only serves transcripts.");
        }
        String sid = path == null ? "" : path.trim();
        if (sid.endsWith(".txt")) {
            sid = sid.substring(0, sid.length() - 4);
        }
        List<ChatTurn> turns = adapter.readTurns(sid);
        String rendered = renderTranscript(null, turns);
        return SourceTextSupport.pageText(id, type(), HarnessComponent.TRANSCRIPTS, sid, rendered, offset, limit);
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) {
        throw new UnsupportedOperationException("External harness source '" + id + "' is read-only.");
    }

    @Override
    public ObjectNode health() {
        SourceInfo info = adapter.discover();
        return MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("adapter", adapter.id())
                .put("displayName", adapter.displayName())
                .put("available", info.available())
                .put("sessionCount", info.sessionCount())
                .put("readable", true)
                .put("writable", false)
                .put("ok", info.available());
    }

    static String renderTranscript(ChatSessionSummary summary, List<ChatTurn> turns) {
        StringBuilder sb = new StringBuilder();
        if (summary != null && summary.title() != null && !summary.title().isBlank()) {
            sb.append("# ").append(summary.title()).append("\n\n");
        }
        if (turns != null) {
            for (ChatTurn turn : turns) {
                String role = turn.role() == null ? "unknown" : turn.role();
                sb.append("[").append(role).append("]\n");
                if (turn.content() != null) {
                    sb.append(turn.content());
                }
                sb.append("\n\n");
            }
        }
        return sb.toString();
    }
}
