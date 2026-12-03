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

import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.ArchiveBlobSyncService;
import ai.kompile.cli.common.blob.ArchiveIndexStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link HarnessSource} backed by any configured {@link ArchiveBlobStore} (S3/R2/MinIO,
 * mounted filesystem, or self-hosted {@code kompile-http} TLS blob server).
 *
 * <p>Reads and writes portable harness components under {@code [prefix/]blobs/components/<component>/<path>},
 * and when searching {@link HarnessComponent#TRANSCRIPTS} also queries existing archive transcript
 * shards via {@link ArchiveBlobSyncService} if present.</p>
 */
public final class BlobStoreHarnessSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final long MAX_SEARCH_BLOB_BYTES = 2 * 1024 * 1024L;
    private static final int MAX_SEARCH_BLOBS_PER_COMPONENT = 200;

    private final String id;
    private final String storeName;
    private final Path kompileHome;
    private final BlobStoreConfig blobConfig;
    private final ArchiveBlobStore store;
    private final String keyPrefix;
    private final Set<HarnessComponent> components;
    private final boolean readable;
    private final boolean writable;

    public BlobStoreHarnessSource(String id,
                                  String storeName,
                                  Path kompileHome,
                                  BlobStoreConfig blobConfig,
                                  ArchiveBlobStore store,
                                  String keyPrefix,
                                  Set<HarnessComponent> components,
                                  boolean readable,
                                  boolean writable) {
        this.id = id;
        this.storeName = storeName;
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.blobConfig = blobConfig;
        this.store = store;
        this.keyPrefix = normalizePrefix(keyPrefix);
        this.components = components;
        this.readable = readable;
        this.writable = writable && !store.isReadOnly();
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String type() {
        return HarnessSourceConfig.TYPE_BLOB_STORE;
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
        String base = basePrefix(component);
        String sub = (prefix == null || prefix.isBlank()) ? "" : prefix.trim().replace('\\', '/');
        String fullPrefix = base + sub;
        List<ArchiveBlobStore.BlobMeta> metas = store.list(fullPrefix);
        List<SourceItem> out = new ArrayList<>();
        for (ArchiveBlobStore.BlobMeta m : metas) {
            if (!m.key().startsWith(base)) continue;
            String rel = m.key().substring(base.length());
            if (!component.isAllowedRelativePath(rel)) continue;
            out.add(new SourceItem(id, type(), component, rel, m.size(), m.lastModified(), m.etag(), "blob"));
        }
        out.sort(Comparator.comparing(SourceItem::path));
        return out;
    }

    @Override
    public List<SourceHit> search(String query, Set<HarnessComponent> requested, int limit) throws IOException {
        if (!readable || query == null || query.isBlank()) {
            return List.of();
        }
        List<String> tokens = SourceTextSupport.tokenizeQuery(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        int cap = limit <= 0 ? 20 : limit;
        List<SourceHit> hits = new ArrayList<>();

        for (HarnessComponent comp : requested) {
            if (!components.contains(comp)) continue;
            List<SourceItem> items = list(comp, "");
            int scanned = 0;
            for (SourceItem item : items) {
                if (scanned >= MAX_SEARCH_BLOBS_PER_COMPONENT) break;
                if (item.size() > MAX_SEARCH_BLOB_BYTES) continue;
                scanned++;
                String text = readWholeBlob(blobKey(comp, item.path()));
                SourceTextSupport.Match m = SourceTextSupport.matchText(item.path(), text, query, tokens);
                if (m != null) {
                    hits.add(new SourceHit(id, type(), comp, item.path(), m.title(), m.snippet(), m.line(), m.score(), "blob"));
                }
            }
            // For transcripts, also surface any hits from archived SQLite FTS5 blob manifests if present.
            if (comp == HarnessComponent.TRANSCRIPTS && blobConfig != null) {
                try {
                    ArchiveBlobSyncService syncSvc = new ArchiveBlobSyncService(kompileHome, null);
                    ArchiveIndexStore.Query q = new ArchiveIndexStore.Query(
                            query, storeName, "", "chats", "all", "", "", "", 0, cap);
                    ArchiveIndexStore.Page page = syncSvc.search(Map.of(storeName, store), blobConfig, q, true);
                    for (ArchiveIndexStore.Hit h : page.hits()) {
                        hits.add(new SourceHit(
                                id, type(), HarnessComponent.TRANSCRIPTS,
                                h.sessionId(),
                                h.sessionId(),
                                h.snippet(),
                                h.line(),
                                1.0,
                                "archive"));
                    }
                } catch (Exception ignored) {
                    // Archive shards are optional; direct component blobs still return cleanly.
                }
            }
        }
        hits.sort(Comparator.comparingDouble(SourceHit::score).reversed().thenComparing(SourceHit::path));
        return hits.size() > cap ? hits.subList(0, cap) : hits;
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        ensureReadable(component);
        String validPath = component.validateRelativePath(path);
        String text = readWholeBlob(blobKey(component, validPath));
        return SourceTextSupport.pageText(id, type(), component, validPath, text, offset, limit);
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) throws IOException {
        ensureWritable(component);
        String validPath = component.validateRelativePath(path);
        String key = blobKey(component, validPath);
        String text = content == null ? "" : content;
        Path tmp = Files.createTempFile("kompile-source-put-", ".tmp");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            String sha = SourceTextSupport.sha256(text);
            ArchiveBlobStore.BlobMeta meta = store.put(key, tmp, sha);
            return new SourceItem(
                    id, type(), component, validPath,
                    meta.size(),
                    meta.lastModified() != null ? meta.lastModified() : Instant.now(),
                    meta.etag().isEmpty() ? sha : meta.etag(),
                    "blob");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    public boolean delete(HarnessComponent component, String path) throws IOException {
        ensureWritable(component);
        String validPath = component.validateRelativePath(path);
        String key = blobKey(component, validPath);
        boolean existed = store.head(key).isPresent();
        if (existed) {
            store.delete(key);
        }
        return existed;
    }

    @Override
    public ObjectNode health() {
        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("blobStore", storeName)
                .put("readable", readable)
                .put("writable", writable);
        if (!keyPrefix.isEmpty()) {
            node.put("prefix", keyPrefix);
        }
        try {
            List<ArchiveBlobStore.BlobMeta> sample = store.list(keyPrefix + "blobs/components/");
            node.put("ok", true).put("componentObjectCount", sample.size());
        } catch (Exception e) {
            node.put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.toString());
        }
        return node;
    }

    @Override
    public void close() throws IOException {
        store.close();
    }

    private String readWholeBlob(String key) throws IOException {
        Path tmp = Files.createTempFile("kompile-source-get-", ".tmp");
        try {
            store.get(key, tmp);
            return Files.readString(tmp, StandardCharsets.UTF_8);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private String basePrefix(HarnessComponent component) {
        return keyPrefix + component.blobPrefix();
    }

    private String blobKey(HarnessComponent component, String validRelativePath) {
        return basePrefix(component) + validRelativePath;
    }

    private static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String p = raw.trim().replace('\\', '/');
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) return "";
        ArchiveBlobStore.validateKey(p);
        return p + "/";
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
