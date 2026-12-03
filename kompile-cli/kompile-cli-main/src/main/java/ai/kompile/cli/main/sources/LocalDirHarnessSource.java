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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@link HarnessSource} backed by any local or mounted directory (NFS share, synced team repo,
 * Syncthing/Dropbox folder, or another Kompile home directory).
 *
 * <p>Resolves component files under {@code <root>/<localDirName>/<path>} (e.g. {@code memory/},
 * {@code skills/}, {@code roles/}, {@code conversations/}) and enforces no-symlink / no-traversal
 * safety.</p>
 */
public final class LocalDirHarnessSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final long MAX_SEARCH_FILE_BYTES = 2 * 1024 * 1024L;

    private final String id;
    private final Path rootDir;
    private final Set<HarnessComponent> components;
    private final boolean readable;
    private final boolean writable;

    public LocalDirHarnessSource(String id,
                                 Path rootDir,
                                 Set<HarnessComponent> components,
                                 boolean readable,
                                 boolean writable) {
        this.id = id;
        this.rootDir = rootDir.toAbsolutePath().normalize();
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
        return HarnessSourceConfig.TYPE_LOCAL_DIR;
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
        Path base = componentDir(component);
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        String cleanPrefix = prefix == null ? "" : prefix.trim().replace('\\', '/');
        List<SourceItem> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(base, 8)) {
            for (Path p : walk.toList()) {
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)) continue;
                String rel = base.relativize(p).toString().replace('\\', '/');
                if (!component.isAllowedRelativePath(rel)) continue;
                if (!cleanPrefix.isEmpty() && !rel.startsWith(cleanPrefix)) continue;
                long size = Files.size(p);
                Instant mod = Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toInstant();
                out.add(new SourceItem(id, type(), component, rel, size, mod, "", "dir"));
            }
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
            for (SourceItem item : list(comp, "")) {
                if (item.size() > MAX_SEARCH_FILE_BYTES) continue;
                Path target = resolveSafe(comp, item.path());
                String text = Files.readString(target, StandardCharsets.UTF_8);
                SourceTextSupport.Match m = SourceTextSupport.matchText(item.path(), text, query, tokens);
                if (m != null) {
                    hits.add(new SourceHit(id, type(), comp, item.path(), m.title(), m.snippet(), m.line(), m.score(), "dir"));
                }
            }
        }
        hits.sort(Comparator.comparingDouble(SourceHit::score).reversed().thenComparing(SourceHit::path));
        return hits.size() > cap ? hits.subList(0, cap) : hits;
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        ensureReadable(component);
        String valid = component.validateRelativePath(path);
        Path target = resolveSafe(component, valid);
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
            throw new NoSuchFileException("Item not found: " + valid);
        }
        String text = Files.readString(target, StandardCharsets.UTF_8);
        return SourceTextSupport.pageText(id, type(), component, valid, text, offset, limit);
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) throws IOException {
        ensureWritable(component);
        String valid = component.validateRelativePath(path);
        Path target = resolveSafe(component, valid);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Refusing to write through symlink: " + target);
        }
        Files.createDirectories(target.getParent());
        String text = content == null ? "" : content;
        Path tmp = Files.createTempFile(target.getParent(), ".source-write-", ".tmp");
        try {
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        return new SourceItem(
                id, type(), component, valid,
                Files.size(target),
                Files.getLastModifiedTime(target, LinkOption.NOFOLLOW_LINKS).toInstant(),
                SourceTextSupport.sha256(text),
                "dir");
    }

    @Override
    public boolean delete(HarnessComponent component, String path) throws IOException {
        ensureWritable(component);
        String valid = component.validateRelativePath(path);
        Path target = resolveSafe(component, valid);
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Refusing to delete symlink: " + target);
        }
        return Files.deleteIfExists(target);
    }

    @Override
    public ObjectNode health() {
        boolean exists = Files.isDirectory(rootDir, LinkOption.NOFOLLOW_LINKS);
        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("path", rootDir.toString())
                .put("exists", exists)
                .put("readable", readable)
                .put("writable", writable)
                .put("ok", exists || writable);
        if (!exists && !writable) {
            node.put("error", "Directory does not exist: " + rootDir);
        }
        return node;
    }

    private Path componentDir(HarnessComponent component) {
        Path preferred = rootDir.resolve(component.localDirName()).normalize();
        if (Files.isDirectory(preferred, LinkOption.NOFOLLOW_LINKS)) {
            return preferred;
        }
        Path byId = rootDir.resolve(component.id()).normalize();
        if (Files.isDirectory(byId, LinkOption.NOFOLLOW_LINKS)) {
            return byId;
        }
        return preferred;
    }

    private Path resolveSafe(HarnessComponent component, String validRelativePath) throws IOException {
        Path base = componentDir(component);
        Path resolved = base.resolve(validRelativePath).normalize();
        if (!resolved.startsWith(base)) {
            throw new IOException("Path escapes source root: " + validRelativePath);
        }
        return resolved;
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
