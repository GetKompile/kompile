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
import ai.kompile.cli.main.install.ArtifactSourceCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Read-only {@link HarnessSource} backed by a GitHub repository's Releases API
 * ({@code owner/repo}). Primarily serves installable runtime companions, backend libraries,
 * distributions, and packaged {@code .zip} extensions via {@link ArtifactSourceCatalog}.
 */
public final class GitHubReleasesHarnessSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Pattern REPO_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$");

    private final String id;
    private final String repo;
    private final boolean readable;

    public GitHubReleasesHarnessSource(String id, String repo, boolean readable) {
        this.id = id;
        String clean = repo == null ? "" : repo.trim();
        if (clean.startsWith("https://github.com/")) {
            clean = clean.substring("https://github.com/".length());
        }
        if (clean.endsWith(".git")) {
            clean = clean.substring(0, clean.length() - 4);
        }
        if (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (!REPO_PATTERN.matcher(clean).matches()) {
            throw new IllegalArgumentException(
                    "GitHub releases source requires ref=<owner>/<repo> (e.g. GetKompile/kompile), got: " + repo);
        }
        this.repo = clean;
        this.readable = readable;
    }

    public String repo() {
        return repo;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String type() {
        return HarnessSourceConfig.TYPE_GITHUB_RELEASES;
    }

    @Override
    public Set<HarnessComponent> supportedComponents() {
        return Set.of(HarnessComponent.EXTENSIONS);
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
    public List<SourceItem> list(HarnessComponent component, String prefix) {
        return List.of();
    }

    @Override
    public List<SourceHit> search(String query, Set<HarnessComponent> components, int limit) {
        return List.of();
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        throw new IOException("Use `kompile sources catalog " + id
                + "` or `kompile sources install " + id + "` for GitHub Releases artifacts.");
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) {
        throw new UnsupportedOperationException("GitHub Releases source '" + id + "' is read-only.");
    }

    @Override
    public ObjectNode health() {
        ObjectNode node = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("repo", repo)
                .put("readable", readable)
                .put("writable", false);
        try {
            int count = ArtifactSourceCatalog.probeGitHubRepo(repo);
            node.put("ok", true)
                    .put("releaseAssetCount", count)
                    .put("message", "GitHub Releases reachable for " + repo + " (" + count + " release asset(s))");
        } catch (IOException e) {
            node.put("ok", false)
                    .put("error", "GitHub Releases probe failed for " + repo + ": " + e.getMessage());
        }
        return node;
    }
}
