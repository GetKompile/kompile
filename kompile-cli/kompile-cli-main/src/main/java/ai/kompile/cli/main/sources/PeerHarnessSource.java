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

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncPeerStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * {@link HarnessSource} backed by a paired Kompile TLS peer ({@link PeerSearchClient}).
 *
 * <p>Searches server-side with zero file copy, reads paged content via {@code peer_read},
 * lists exposed inventory via {@code inventory}, and writes/deletes component items on
 * writable peers via {@code apply}.</p>
 */
public final class PeerHarnessSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final String id;
    private final String peerName;
    private final Path kompileHome;
    private final Path workDir;
    private final Set<HarnessComponent> components;
    private final boolean readable;
    private final boolean writable;

    public PeerHarnessSource(String id,
                             String peerName,
                             Path kompileHome,
                             Path workDir,
                             Set<HarnessComponent> components,
                             boolean readable,
                             boolean writable) {
        this.id = id;
        this.peerName = peerName;
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workDir = workDir;
        this.components = components;
        this.readable = readable;
        this.writable = writable;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String type() {
        return HarnessSourceConfig.TYPE_PEER;
    }

    @Override
    public Set<HarnessComponent> supportedComponents() {
        return components;
    }

    @Override
    public boolean isReadable() {
        return readable;
    }

    @Override
    public boolean isWritable() {
        return writable;
    }

    @Override
    public List<SourceItem> list(HarnessComponent component, String prefix) throws IOException {
        ensureReadable(component);
        String cleanPrefix = prefix == null ? "" : prefix.trim();
        List<ObjectNode> raw = PeerSearchClient.listFromPeer(kompileHome, peerName, component.syncCatalogName());
        List<SourceItem> out = new ArrayList<>();
        for (ObjectNode entry : raw) {
            String path = entry.path("path").asText("");
            if (path.isEmpty() || !component.isAllowedRelativePath(path)) continue;
            if (!cleanPrefix.isEmpty() && !path.startsWith(cleanPrefix)) continue;
            out.add(new SourceItem(
                    id,
                    type(),
                    component,
                    path,
                    entry.path("size").asLong(0),
                    Instant.ofEpochMilli(entry.path("mtimeMillis").asLong(0)),
                    entry.path("sha256").asText(""),
                    "global"));
        }
        return out;
    }

    @Override
    public List<SourceHit> search(String query, Set<HarnessComponent> requested, int limit) throws IOException {
        if (!readable) {
            return List.of();
        }
        ObjectNode req = MAPPER.createObjectNode()
                .put("query", query)
                .put("limit", limit <= 0 ? 20 : limit);
        ArrayNode compArr = req.putArray("components");
        for (HarnessComponent c : requested) {
            if (components.contains(c)) {
                compArr.add(c.syncCatalogName());
            }
        }
        if (compArr.isEmpty()) {
            return List.of();
        }
        PeerSearchClient.SearchResult res = PeerSearchClient.search(kompileHome, workDir, peerName, false, req);
        if (!res.peerErrors().isEmpty() && res.peerHits().isEmpty()) {
            throw new IOException(res.peerErrors().values().iterator().next());
        }
        List<SourceHit> out = new ArrayList<>();
        for (ObjectNode h : res.peerHits()) {
            HarnessComponent comp;
            try {
                comp = HarnessComponent.parse(h.path("component").asText(""));
            } catch (IllegalArgumentException ignored) {
                continue;
            }
            String path = h.path("path").asText(h.path("sessionId").asText(""));
            String title = h.path("name").asText(path);
            out.add(new SourceHit(
                    id,
                    type(),
                    comp,
                    path,
                    title,
                    h.path("snippet").asText(""),
                    h.path("line").asInt(1),
                    h.path("score").asDouble(1.0),
                    h.path("scope").asText("global")));
        }
        return out;
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        ensureReadable(component);
        String validPath = component == HarnessComponent.TRANSCRIPTS
                ? path.trim()
                : component.validateRelativePath(path);
        ObjectNode resp = PeerSearchClient.readFromPeer(
                kompileHome, peerName, component.syncCatalogName(), validPath, "global",
                Math.max(1, offset), limit <= 0 ? SourceTextSupport.DEFAULT_READ_LIMIT : limit);
        return new SourceContent(
                id,
                type(),
                component,
                validPath,
                resp.path("content").asText(""),
                resp.path("offset").asInt(Math.max(1, offset)),
                resp.path("returnedLines").asInt(0),
                resp.path("totalLines").asInt(0),
                resp.path("truncated").asBoolean(false));
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) throws IOException {
        ensureWritable(component);
        String validPath = component.validateRelativePath(path);
        byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        ObjectNode resp = PeerSearchClient.writeToPeer(
                kompileHome, peerName, component.syncCatalogName(), validPath, bytes);
        return new SourceItem(
                id,
                type(),
                component,
                validPath,
                bytes.length,
                Instant.now(),
                resp.path("sha256").asText(SourceTextSupport.sha256(content)),
                "global");
    }

    @Override
    public boolean delete(HarnessComponent component, String path) throws IOException {
        ensureWritable(component);
        String validPath = component.validateRelativePath(path);
        PeerSearchClient.deleteFromPeer(kompileHome, peerName, component.syncCatalogName(), validPath);
        return true;
    }

    @Override
    public ObjectNode health() {
        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("peer", peerName)
                .put("readable", readable)
                .put("writable", writable);
        try {
            Optional<ObjectNode> meta = new SyncPeerStore(kompileHome).loadPeer(peerName);
            if (meta.isEmpty()) {
                node.put("ok", false).put("error", "Peer '" + peerName + "' is not registered in SyncPeerStore");
                return node;
            }
            ObjectNode p = meta.get();
            boolean hasTls = p.hasNonNull("address");
            node.put("hasTlsAddress", hasTls);
            if (hasTls) {
                node.put("address", p.path("address").asText());
                // Verify live reachability via inventory or lightweight search.
                if (components.isEmpty()) {
                    node.put("ok", true);
                } else {
                    ObjectNode probeReq = MAPPER.createObjectNode().put("query", "__kompile_probe__").put("limit", 1);
                    probeReq.putArray("components").add(components.iterator().next().syncCatalogName());
                    PeerSearchClient.SearchResult r = PeerSearchClient.search(kompileHome, workDir, peerName, false, probeReq);
                    if (!r.peerErrors().isEmpty()) {
                        node.put("ok", false).put("error", r.peerErrors().values().iterator().next());
                    } else {
                        node.put("ok", true);
                    }
                }
            } else {
                node.put("ok", false).put("error", "Peer has no tls:// address (SSH-only)");
            }
        } catch (Exception e) {
            node.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.toString());
        }
        return node;
    }

    private void ensureReadable(HarnessComponent component) {
        if (!readable) {
            throw new UnsupportedOperationException("Source '" + id + "' is write-only.");
        }
        if (!components.contains(component)) {
            throw new IllegalArgumentException("Source '" + id + "' does not enable component '" + component.id() + "'.");
        }
    }

    private void ensureWritable(HarnessComponent component) {
        if (!writable) {
            throw new UnsupportedOperationException("Source '" + id + "' is read-only.");
        }
        if (!components.contains(component)) {
            throw new IllegalArgumentException("Source '" + id + "' does not enable component '" + component.id() + "'.");
        }
    }
}
