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
import ai.kompile.cli.main.github.GitHubApiClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read-only {@link HarnessSource} over the files of a GitHub repository.
 *
 * <p>{@code ref} is {@code [https://github.com/]<owner>/<repo>[@<branch|tag|sha>][:<subdir>]}; the entry's
 * {@code prefix} is appended to the subdirectory. Components map like a local-dir source:
 * {@code <subdir>/<component dir>/<path>} (e.g. {@code skills/}, {@code roles/}, {@code memory/}).
 * When exactly one component is enabled and the repository has no directory for it, the
 * subdirectory itself is that component, so {@code ref=acme/handbook:docs components=memories}
 * reads every file under {@code docs/}.</p>
 *
 * <p>Listing is one commit lookup plus one recursive Trees API call. File contents are fetched
 * through the Blobs API and cached by blob SHA under {@code <project>/.kompile/cache/github}
 * (verified against the git object id on every read), so a pinned commit never refetches a file.</p>
 */
public final class GitHubRepoHarnessSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    /** Largest file read through the source (the Blobs API itself allows 100 MB). */
    static final long MAX_READ_BYTES = 8L * 1024 * 1024;
    static final long MAX_SEARCH_FILE_BYTES = 1024L * 1024;
    /** Uncached blob downloads one search may trigger; cached blobs are always searched. */
    static final int MAX_SEARCH_FETCHES = 100;

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern REPO_SPEC = Pattern.compile(
            "^(?<owner>[A-Za-z0-9._-]+)/(?<repo>[A-Za-z0-9._-]+?)(?:\\.git)?(?:@(?<ref>[^:]+))?(?::(?<subdir>.+))?$");

    /** A parsed repository reference. {@code ref} is null for the default branch, {@code subdir} is "" for the root. */
    public record RepoRef(String host, String owner, String repo, String ref, String subdir) {

        public String slug() {
            return owner + "/" + repo;
        }

        public static RepoRef parse(String raw, String prefix) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException(usage(raw));
            }
            String spec = raw.trim();
            String host = GitHubApiClient.DEFAULT_HOST;
            String lower = spec.toLowerCase(Locale.ROOT);
            if (lower.startsWith("https://") || lower.startsWith("http://")) {
                URI uri;
                try {
                    uri = URI.create(spec.replace(" ", "%20"));
                } catch (IllegalArgumentException bad) {
                    throw new IllegalArgumentException(usage(raw), bad);
                }
                if (uri.getHost() == null) {
                    throw new IllegalArgumentException(usage(raw));
                }
                host = uri.getHost();
                spec = uri.getRawPath() == null ? "" : uri.getRawPath();
                while (spec.startsWith("/")) spec = spec.substring(1);
            } else {
                int slash = spec.indexOf('/');
                int stop = firstOf(spec, '@', ':');
                if (slash > 0 && (stop < 0 || slash < stop) && spec.substring(0, slash).contains(".")
                        && spec.indexOf('/', slash + 1) > 0) {
                    host = spec.substring(0, slash);
                    spec = spec.substring(slash + 1);
                }
            }
            while (spec.endsWith("/")) spec = spec.substring(0, spec.length() - 1);
            if (spec.contains("/tree/") || spec.contains("/blob/")) {
                throw new IllegalArgumentException("Browser URLs are not accepted as a repository ref; use "
                        + "<owner>/<repo>@<branch>:<subdir> instead of " + raw);
            }
            Matcher m = REPO_SPEC.matcher(spec);
            if (!m.matches()) {
                throw new IllegalArgumentException(usage(raw));
            }
            String ref = m.group("ref");
            if (ref != null) {
                ref = ref.trim();
                if (ref.isEmpty() || ref.contains("..") || ref.startsWith("/") || ref.endsWith("/")) {
                    throw new IllegalArgumentException("Invalid git ref in " + raw);
                }
            }
            if (!GitHubApiClient.isGitHubHost(host)) {
                throw new IllegalArgumentException("Only github.com repositories are supported (got host '" + host
                        + "'): stored GitHub tokens are never sent to another host.");
            }
            String subdir = joinSubdir(m.group("subdir"), prefix);
            return new RepoRef(GitHubApiClient.DEFAULT_HOST, m.group("owner"), m.group("repo"), ref, subdir);
        }

        private static int firstOf(String s, char a, char b) {
            int ia = s.indexOf(a);
            int ib = s.indexOf(b);
            if (ia < 0) return ib;
            if (ib < 0) return ia;
            return Math.min(ia, ib);
        }

        static String joinSubdir(String fromRef, String prefix) {
            StringBuilder out = new StringBuilder();
            for (String part : new String[] {fromRef, prefix}) {
                if (part == null || part.isBlank()) continue;
                for (String seg : part.trim().replace('\\', '/').split("/")) {
                    if (seg.isEmpty() || ".".equals(seg)) continue;
                    if ("..".equals(seg) || !SEGMENT.matcher(seg).matches()) {
                        throw new IllegalArgumentException("Invalid repository subdirectory segment '" + seg + "'");
                    }
                    if (!out.isEmpty()) out.append('/');
                    out.append(seg);
                }
            }
            return out.toString();
        }

        private static String usage(String raw) {
            return "GitHub repo source requires ref=[https://github.com/]<owner>/<repo>[@<branch|tag|sha>][:<subdir>]"
                    + " (e.g. acme/agent-config@main:.kompile), got: " + raw;
        }
    }

    /** One blob of the listed tree. */
    record TreeBlob(String path, String sha, long size) { }

    private record Snapshot(String commitSha, String treeSha, List<TreeBlob> blobs, boolean truncated) { }

    private final String id;
    private final RepoRef repoRef;
    private final Set<HarnessComponent> components;
    private final boolean readable;
    private final GitHubApiClient client;
    private final Path cacheDir;
    private Snapshot snapshot;

    /**
     * @param cacheRoot the {@code .../.kompile/cache/github} directory; blobs land under
     *                  {@code <cacheRoot>/<host>/<owner>/<repo>/}.
     */
    public GitHubRepoHarnessSource(String id,
                                   RepoRef repoRef,
                                   Set<HarnessComponent> components,
                                   boolean readable,
                                   GitHubApiClient client,
                                   Path cacheRoot) {
        this.id = id;
        this.repoRef = repoRef;
        this.components = components;
        this.readable = readable;
        this.client = client;
        this.cacheDir = cacheRoot.toAbsolutePath().normalize()
                .resolve(repoRef.host()).resolve(repoRef.owner()).resolve(repoRef.repo());
    }

    public RepoRef repoRef() {
        return repoRef;
    }

    Path cacheDir() {
        return cacheDir;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String type() {
        return HarnessSourceConfig.TYPE_GITHUB_REPO;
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
        return false;
    }

    @Override
    public List<SourceItem> list(HarnessComponent component, String prefix) throws IOException {
        ensureReadable(component);
        String cleanPrefix = prefix == null ? "" : prefix.trim().replace('\\', '/');
        List<SourceItem> out = new ArrayList<>();
        for (Map.Entry<String, TreeBlob> e : componentBlobs(component).entrySet()) {
            if (!cleanPrefix.isEmpty() && !e.getKey().startsWith(cleanPrefix)) continue;
            TreeBlob blob = e.getValue();
            out.add(new SourceItem(id, type(), component, e.getKey(), blob.size(), null, "", "github"));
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
        int fetchBudget = MAX_SEARCH_FETCHES;
        List<SourceHit> hits = new ArrayList<>();
        for (HarnessComponent comp : requested) {
            if (!components.contains(comp)) continue;
            for (Map.Entry<String, TreeBlob> e : componentBlobs(comp).entrySet()) {
                TreeBlob blob = e.getValue();
                if (blob.size() > MAX_SEARCH_FILE_BYTES) continue;
                boolean cached = Files.isRegularFile(blobFile(blob.sha()));
                if (!cached) {
                    if (fetchBudget <= 0) continue;
                    fetchBudget--;
                }
                String text;
                try {
                    text = text(blob);
                } catch (IOException binaryOrUnreadable) {
                    continue;
                }
                SourceTextSupport.Match m = SourceTextSupport.matchText(e.getKey(), text, query, tokens);
                if (m != null) {
                    hits.add(new SourceHit(id, type(), comp, e.getKey(), m.title(), m.snippet(), m.line(), m.score(), "github"));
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
        TreeBlob blob = componentBlobs(component).get(valid);
        if (blob == null) {
            throw new NoSuchFileException("Item not found in " + repoRef.slug() + ": " + valid);
        }
        return SourceTextSupport.pageText(id, type(), component, valid, text(blob), offset, limit);
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) {
        throw new UnsupportedOperationException("GitHub repo source '" + id + "' is read-only.");
    }

    @Override
    public ObjectNode health() {
        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("host", repoRef.host())
                .put("repo", repoRef.slug())
                .put("ref", repoRef.ref() == null ? "(default branch)" : repoRef.ref())
                .put("subdir", repoRef.subdir())
                .put("readable", readable)
                .put("writable", false)
                .put("authenticated", client.authenticated())
                .put("tokenSource", client.tokenSource())
                .put("cacheDir", cacheDir.toString());
        try {
            Snapshot snap = snapshot();
            ArrayNode found = node.putArray("components");
            for (HarnessComponent comp : components) {
                int count = componentBlobs(comp).size();
                if (count > 0) {
                    found.addObject().put("component", comp.id()).put("files", count);
                }
            }
            node.put("ok", true)
                    .put("commit", snap.commitSha())
                    .put("treeFiles", snap.blobs().size())
                    .put("truncated", snap.truncated())
                    .put("message", "GitHub repo " + repoRef.slug() + " reachable at " + shortSha(snap.commitSha())
                            + (snap.truncated() ? " (tree truncated by GitHub; very large repositories list partially)" : ""));
        } catch (IOException e) {
            node.put("ok", false).put("error", e.getMessage());
        }
        return node;
    }

    // ── tree ────────────────────────────────────────────────────────────────

    private Snapshot snapshot() throws IOException {
        if (snapshot != null) {
            return snapshot;
        }
        String base = "/repos/" + repoRef.owner() + "/" + repoRef.repo();
        String ref = repoRef.ref() == null ? "HEAD" : repoRef.ref();
        JsonNode commit = client.get(base + "/commits/" + GitHubApiClient.encodePath(ref));
        String commitSha = commit.path("sha").asText("");
        String treeSha = commit.path("commit").path("tree").path("sha").asText("");
        if (commitSha.isBlank() || treeSha.isBlank()) {
            throw new IOException("GitHub returned no commit for " + repoRef.slug() + "@" + ref);
        }
        JsonNode tree = cachedTree(treeSha);
        if (tree == null) {
            tree = client.get(base + "/git/trees/" + treeSha + "?recursive=1");
            storeTree(treeSha, tree);
        }
        List<TreeBlob> blobs = new ArrayList<>();
        for (JsonNode n : tree.path("tree")) {
            if (!"blob".equals(n.path("type").asText(""))) continue;
            String mode = n.path("mode").asText("");
            if ("120000".equals(mode) || "160000".equals(mode)) continue; // symlinks, submodules
            String path = n.path("path").asText("");
            String sha = n.path("sha").asText("");
            if (path.isBlank() || !isHexSha(sha)) continue;
            blobs.add(new TreeBlob(path, sha, n.path("size").asLong(0L)));
        }
        snapshot = new Snapshot(commitSha, treeSha, List.copyOf(blobs), tree.path("truncated").asBoolean(false));
        return snapshot;
    }

    /** Blobs of one component keyed by their path relative to the component directory. */
    private Map<String, TreeBlob> componentBlobs(HarnessComponent component) throws IOException {
        List<TreeBlob> blobs = snapshot().blobs();
        String root = repoRef.subdir().isEmpty() ? "" : repoRef.subdir() + "/";
        Map<String, TreeBlob> byDir = underDir(blobs, root + component.localDirName() + "/", component);
        if (byDir.isEmpty() && !component.id().equals(component.localDirName())) {
            byDir = underDir(blobs, root + component.id() + "/", component);
        }
        if (byDir.isEmpty() && components.size() == 1 && components.contains(component)) {
            byDir = underDir(blobs, root, component);
        }
        return byDir;
    }

    private static Map<String, TreeBlob> underDir(List<TreeBlob> blobs, String dirPrefix, HarnessComponent component) {
        Map<String, TreeBlob> out = new LinkedHashMap<>();
        for (TreeBlob blob : blobs) {
            if (!blob.path().startsWith(dirPrefix)) continue;
            String rel = blob.path().substring(dirPrefix.length());
            if (rel.isEmpty() || !component.isAllowedRelativePath(rel)) continue;
            out.put(rel, blob);
        }
        return out;
    }

    private JsonNode cachedTree(String treeSha) {
        Path file = cacheDir.resolve("trees").resolve(treeSha + ".json");
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(file.toFile());
            return node != null && node.path("tree").isArray() ? node : null;
        } catch (IOException corrupt) {
            return null;
        }
    }

    private void storeTree(String treeSha, JsonNode tree) {
        try {
            writeAtomically(cacheDir.resolve("trees").resolve(treeSha + ".json"),
                    MAPPER.writeValueAsBytes(tree));
        } catch (IOException cacheWriteFailure) {
            // The cache is an optimisation; the listing itself already succeeded.
        }
    }

    // ── blobs ───────────────────────────────────────────────────────────────

    private String text(TreeBlob blob) throws IOException {
        if (blob.size() > MAX_READ_BYTES) {
            throw new IOException(blob.path() + " is " + blob.size() + " bytes; files over "
                    + MAX_READ_BYTES + " bytes are not read through a GitHub repo source.");
        }
        byte[] bytes = blobBytes(blob);
        for (byte b : bytes) {
            if (b == 0) {
                throw new IOException(blob.path() + " is a binary file.");
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException notUtf8) {
            throw new IOException(blob.path() + " is not UTF-8 text.", notUtf8);
        }
    }

    private byte[] blobBytes(TreeBlob blob) throws IOException {
        Path file = blobFile(blob.sha());
        if (Files.isRegularFile(file)) {
            byte[] cached = Files.readAllBytes(file);
            if (blob.sha().equalsIgnoreCase(gitBlobSha(cached))) {
                return cached;
            }
            Files.deleteIfExists(file);
        }
        JsonNode node = client.get("/repos/" + repoRef.owner() + "/" + repoRef.repo() + "/git/blobs/" + blob.sha());
        String encoding = node.path("encoding").asText("");
        String content = node.path("content").asText("");
        byte[] bytes;
        if ("base64".equalsIgnoreCase(encoding)) {
            bytes = Base64.getMimeDecoder().decode(content);
        } else if ("utf-8".equalsIgnoreCase(encoding) || "utf8".equalsIgnoreCase(encoding)) {
            bytes = content.getBytes(StandardCharsets.UTF_8);
        } else {
            throw new IOException("GitHub returned blob " + blob.sha() + " with unsupported encoding '" + encoding + "'");
        }
        if (!blob.sha().equalsIgnoreCase(gitBlobSha(bytes))) {
            throw new IOException("GitHub blob " + blob.sha() + " for " + blob.path() + " failed its object-id check.");
        }
        writeAtomically(file, bytes);
        return bytes;
    }

    private Path blobFile(String sha) {
        String s = sha.toLowerCase(Locale.ROOT);
        return cacheDir.resolve("blobs").resolve(s.substring(0, 2)).resolve(s);
    }

    /** The git object id of a blob: SHA-1 over {@code "blob <len>\0" + content}. */
    static String gitBlobSha(byte[] content) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
            md.update(content);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean isHexSha(String sha) {
        return sha != null && sha.length() >= 40 && sha.chars().allMatch(c -> Character.digit(c, 16) >= 0);
    }

    private static String shortSha(String sha) {
        return sha.length() > 12 ? sha.substring(0, 12) : sha;
    }

    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), ".gh-", ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private void ensureReadable(HarnessComponent component) {
        if (!readable) {
            throw new UnsupportedOperationException("Source '" + id + "' is disabled for reads.");
        }
        if (!components.contains(component)) {
            throw new IllegalArgumentException("Source '" + id + "' does not enable component '" + component.id() + "'.");
        }
    }
}
