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
import ai.kompile.cli.main.chat.tools.ExternalHarnessMemoryDiscovery;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Read-only {@link HarnessSource} unifying third-party CLI harness memories
 * ({@link HarnessComponent#MEMORIES} via {@link ExternalHarnessMemoryDiscovery} for
 * Hermes, Claude Code, Codex, Antigravity/agy, Gemini, Qwen, and OpenCode) and
 * local transcript stores ({@link HarnessComponent#TRANSCRIPTS} via {@link ChatSourceAdapter}).
 */
public final class ExternalHarnessChatSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_SEARCH_SESSIONS = 150;

    private final String id;
    private final String harnessId;
    private final ChatSourceAdapter adapter;
    private final ExternalHarnessMemoryDiscovery memoryDiscovery;
    private final Path workDir;

    public ExternalHarnessChatSource(String id, ChatSourceAdapter adapter) {
        this(id, adapter.id(), adapter, null, null);
    }

    public ExternalHarnessChatSource(
            String id,
            String harnessId,
            ChatSourceAdapter adapter,
            ExternalHarnessMemoryDiscovery memoryDiscovery,
            Path workDir) {
        this.id = id;
        this.harnessId = ExternalHarnessMemoryDiscovery.normalizeHarness(
                harnessId != null && !harnessId.isBlank() ? harnessId : (adapter != null ? adapter.id() : id));
        this.adapter = adapter;
        this.memoryDiscovery = memoryDiscovery;
        this.workDir = (workDir == null ? Path.of(System.getProperty("user.dir", ".")) : workDir)
                .toAbsolutePath().normalize();
    }

    public ChatSourceAdapter adapter() {
        return adapter;
    }

    public String harnessId() {
        return harnessId;
    }

    private boolean supportsMemories() {
        return memoryDiscovery != null && ExternalHarnessMemoryDiscovery.isKnownHarness(harnessId);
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
        EnumSet<HarnessComponent> comps = EnumSet.noneOf(HarnessComponent.class);
        if (supportsMemories()) comps.add(HarnessComponent.MEMORIES);
        if (adapter != null) comps.add(HarnessComponent.TRANSCRIPTS);
        return comps.isEmpty() ? EnumSet.of(HarnessComponent.TRANSCRIPTS) : comps;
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
        String cleanPrefix = prefix == null ? "" : prefix.trim();
        if (component == HarnessComponent.MEMORIES && supportsMemories()) {
            List<SourceItem> out = new ArrayList<>();
            ExternalHarnessMemoryDiscovery.HarnessSummary summary =
                    memoryDiscovery.discoverHarness(workDir, harnessId);
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : summary.files()) {
                if (!cleanPrefix.isEmpty() && !f.displayPath().startsWith(cleanPrefix)) continue;
                out.add(new SourceItem(
                        id,
                        type(),
                        HarnessComponent.MEMORIES,
                        f.displayPath(),
                        f.sizeBytes(),
                        Instant.ofEpochMilli(Math.max(0L, f.lastModifiedMillis())),
                        "",
                        f.origin()));
            }
            return out;
        }
        if (component == HarnessComponent.TRANSCRIPTS && adapter != null) {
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
        return List.of();
    }

    @Override
    public List<SourceHit> search(String query, Set<HarnessComponent> requested, int limit) throws IOException {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        List<String> tokens = SourceTextSupport.tokenizeQuery(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        int cap = limit <= 0 ? 20 : limit;
        List<SourceHit> hits = new ArrayList<>();

        if (requested.contains(HarnessComponent.MEMORIES) && supportsMemories()) {
            ExternalHarnessMemoryDiscovery.HarnessSummary summary =
                    memoryDiscovery.discoverHarness(workDir, harnessId);
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : summary.files()) {
                try {
                    String content = Files.readString(f.absolutePath(), StandardCharsets.UTF_8);
                    SourceTextSupport.Match m = SourceTextSupport.matchText(f.displayPath(), content, query, tokens);
                    if (m != null) {
                        hits.add(new SourceHit(
                                id,
                                type(),
                                HarnessComponent.MEMORIES,
                                f.displayPath(),
                                summary.label() + " · " + f.displayPath(),
                                m.snippet(),
                                m.line(),
                                m.score(),
                                f.origin()));
                    }
                } catch (IOException ignored) {
                    // Skip unreadable file.
                }
            }
        }

        if (requested.contains(HarnessComponent.TRANSCRIPTS) && adapter != null) {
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
        }

        hits.sort(Comparator.comparingDouble(SourceHit::score).reversed().thenComparing(SourceHit::path));
        return hits.size() > cap ? hits.subList(0, cap) : hits;
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        if (component == HarnessComponent.MEMORIES && supportsMemories()) {
            String requested = path == null ? "" : path.replace('\\', '/').trim();
            ExternalHarnessMemoryDiscovery.HarnessSummary summary =
                    memoryDiscovery.discoverHarness(workDir, harnessId);
            ExternalHarnessMemoryDiscovery.DiscoveredFile match = null;
            for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : summary.files()) {
                if (f.displayPath().equals(requested) || f.displayPath().equalsIgnoreCase(requested)) {
                    match = f;
                    break;
                }
            }
            if (match == null) {
                for (ExternalHarnessMemoryDiscovery.DiscoveredFile f : summary.files()) {
                    String base = f.absolutePath().getFileName().toString();
                    if (base.equals(requested) || base.equalsIgnoreCase(requested)
                            || f.displayPath().toLowerCase(Locale.ROOT).endsWith("/" + requested.toLowerCase(Locale.ROOT))) {
                        match = f;
                        break;
                    }
                }
            }
            if (match == null) {
                throw new IllegalArgumentException("Memory file '" + path + "' not found in external harness '" + id + "'.");
            }
            String content = Files.readString(match.absolutePath(), StandardCharsets.UTF_8);
            return SourceTextSupport.pageText(id, type(), HarnessComponent.MEMORIES, match.displayPath(), content, offset, limit);
        }
        if (component == HarnessComponent.TRANSCRIPTS && adapter != null) {
            String sid = path == null ? "" : path.trim();
            if (sid.endsWith(".txt")) {
                sid = sid.substring(0, sid.length() - 4);
            }
            List<ChatTurn> turns = adapter.readTurns(sid);
            String rendered = renderTranscript(null, turns);
            return SourceTextSupport.pageText(id, type(), HarnessComponent.TRANSCRIPTS, sid, rendered, offset, limit);
        }
        throw new IllegalArgumentException("External harness source '" + id + "' does not serve component '" + component.id() + "'.");
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) {
        throw new UnsupportedOperationException("External harness source '" + id + "' is read-only.");
    }

    @Override
    public ObjectNode health() {
        SourceInfo info = adapter != null ? adapter.discover() : null;
        ExternalHarnessMemoryDiscovery.HarnessSummary memSummary = supportsMemories()
                ? memoryDiscovery.discoverHarness(workDir, harnessId) : null;
        int memCount = memSummary != null ? memSummary.files().size() : 0;
        int sessionCount = info != null ? info.sessionCount() : 0;
        boolean available = memCount > 0 || (info != null && info.available());
        String displayName = adapter != null ? adapter.displayName()
                : ExternalHarnessMemoryDiscovery.labelFor(harnessId);

        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("adapter", harnessId)
                .put("displayName", displayName)
                .put("available", available)
                .put("memoryFileCount", memCount)
                .put("sessionCount", sessionCount)
                .put("readable", true)
                .put("writable", false)
                .put("ok", available);
        if (memSummary != null && !memSummary.detectedRoots().isEmpty()) {
            ArrayNode roots = node.putArray("memoryRoots");
            for (Path root : memSummary.detectedRoots()) {
                roots.add(root.toString());
            }
        }
        return node;
    }

    private static String renderTranscript(ChatSessionSummary summary, List<ChatTurn> turns) {
        StringBuilder sb = new StringBuilder();
        if (summary != null && summary.title() != null && !summary.title().isBlank()) {
            sb.append("# ").append(summary.title()).append("\n\n");
        }
        if (turns != null) {
            for (ChatTurn t : turns) {
                if (t == null) continue;
                String role = t.role() != null && !t.role().isBlank() ? t.role() : "message";
                sb.append('[').append(role).append("]\n");
                if (t.content() != null && !t.content().isBlank()) {
                    sb.append(t.content().trim()).append("\n\n");
                }
            }
        }
        return sb.toString();
    }
}
