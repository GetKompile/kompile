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

import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.sync.PeerIdentityGuard;
import ai.kompile.cli.main.sync.SyncPeerStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Unified orchestration service for Kompile's multi-source harness component system.
 *
 * <p>Mixes TLS peers, blob stores (S3/R2/MinIO, filesystem, kompile-http), local/shared directories,
 * and external CLI harness transcript stores under one API for reading, writing, searching,
 * listing, pulling (importing), and pushing (exporting) agent harness components.</p>
 */
public final class HarnessSourceService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int SOURCE_QUERY_TIMEOUT_SECONDS = 20;

    private final Path kompileHome;
    private final Path workDir;
    private final HarnessSourceRegistry registry;

    public HarnessSourceService(Path kompileHome, Path workDir) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workDir = workDir != null ? workDir.toAbsolutePath().normalize() : null;
        this.registry = new HarnessSourceRegistry(this.kompileHome, this.workDir);
    }

    public HarnessSourceRegistry registry() {
        return registry;
    }

    /**
     * The global {@code sources.json}, the project's {@code <project>/.kompile/config/sources.json}
     * (null without a project store) and the merged view in which project entries win.
     *
     * <p>A project store can arrive with a {@code git clone}, so only read-only {@code github-repo}
     * entries are honoured from it — never a writable target or a {@code defaultWriteFor} claim that
     * could redirect where memories and skills are written. Other entries are reported as ignored.</p>
     */
    private record Configs(HarnessSourceConfig global,
                           HarnessSourceConfig project,
                           Path projectDir,
                           String projectError,
                           Set<String> projectNames,
                           List<String> projectIgnored,
                           HarnessSourceConfig merged) {
        boolean isProject(String name) {
            return projectNames.contains(name);
        }

        /** The project config for a mutation; an unreadable one is never overwritten. */
        HarnessSourceConfig writableProject() {
            if (projectDir == null) {
                throw new IllegalArgumentException("github-repo sources are stored per project in "
                        + "<project>/.kompile/config/sources.json; run inside a project directory or pass --project <dir>.");
            }
            if (projectError != null) {
                throw new IllegalStateException(projectError + " Fix or remove it before changing project sources.");
            }
            return project;
        }
    }

    private Configs loadConfigs() throws IOException {
        HarnessSourceConfig global = HarnessSourceConfig.load(kompileHome);
        Path projectDir = registry.projectKompileDir().orElse(null);
        HarnessSourceConfig project = null;
        String projectError = null;
        if (projectDir != null) {
            try {
                project = HarnessSourceConfig.load(projectDir);
            } catch (IOException unreadable) {
                projectError = "Project sources config " + HarnessSourceConfig.configFile(projectDir)
                        + " is unreadable (" + unreadable.getMessage() + ").";
            }
        }
        HarnessSourceConfig merged = new HarnessSourceConfig();
        merged.sources.putAll(global.sources);
        Set<String> projectNames = new LinkedHashSet<>();
        List<String> ignored = new ArrayList<>();
        if (project != null) {
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : project.sources.entrySet()) {
                HarnessSourceConfig.SourceEntry se = e.getValue();
                if (se == null || !isGitHubRepo(se.type)) {
                    ignored.add(e.getKey());
                    continue;
                }
                se.mode = HarnessSourceConfig.MODE_READ_ONLY;
                se.defaultWriteFor = new ArrayList<>();
                merged.sources.put(e.getKey(), se);
                projectNames.add(e.getKey());
            }
        }
        return new Configs(global, project, projectDir, projectError, projectNames, ignored, merged);
    }

    private static boolean isGitHubRepo(String type) {
        try {
            return HarnessSourceConfig.TYPE_GITHUB_REPO.equals(HarnessSourceConfig.normalizeType(type));
        } catch (IllegalArgumentException unknown) {
            return false;
        }
    }

    public ObjectNode status() throws IOException {
        Configs configs = loadConfigs();
        HarnessSourceConfig cfg = configs.merged();
        List<HarnessSourceRegistry.DiscoveredBackend> discovered = registry.discover(cfg);
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", true)
                .put("configFile", HarnessSourceConfig.configFile(kompileHome).toString())
                .put("configuredCount", cfg.sources.size());
        if (configs.projectDir() != null) {
            out.put("projectConfigFile", HarnessSourceConfig.configFile(configs.projectDir()).toString());
            if (configs.projectError() != null) {
                out.put("projectConfigError", configs.projectError());
            }
            if (!configs.projectIgnored().isEmpty()) {
                out.set("projectIgnoredSources", MAPPER.valueToTree(configs.projectIgnored()));
                out.put("projectIgnoredNotice", "Project sources.json only configures github-repo sources; "
                        + "other entries there are ignored: " + configs.projectIgnored());
            }
        }

        ArrayNode arr = out.putArray("sources");
        ObjectNode defaultWriteTargets = out.putObject("defaultWriteTargets");
        for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
            arr.add(entryToJson(e.getKey(), e.getValue(), false)
                    .put("scope", configs.isProject(e.getKey()) ? "project" : "global"));
            HarnessSourceConfig.SourceEntry se = e.getValue();
            if (se != null && se.allowsWrite() && se.defaultWriteFor != null) {
                for (String comp : se.defaultWriteFor) {
                    if (comp != null && !comp.isBlank() && !defaultWriteTargets.has(comp)) {
                        defaultWriteTargets.put(comp, e.getKey());
                    }
                }
            }
        }
        Map<String, HarnessSourceConfig.SourceEntry> effective = registry.effectiveSources(cfg);
        Set<String> autoDetectedNames = new LinkedHashSet<>();
        for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : effective.entrySet()) {
            if (cfg.sources.containsKey(e.getKey())) continue;
            autoDetectedNames.add(e.getKey());
            arr.add(entryToJson(e.getKey(), e.getValue(), true));
        }
        out.put("autoDetectedCount", autoDetectedNames.size());
        if (defaultWriteTargets.size() > 0) {
            out.put("offlineStorageNotice", activeRemoteStorageNotice(defaultWriteTargets));
        }
        ArrayNode discArr = out.putArray("discovered");
        int unattached = 0;
        for (HarnessSourceRegistry.DiscoveredBackend d : discovered) {
            boolean autoActive = !d.alreadyAttached()
                    && (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equalsIgnoreCase(d.type())
                    || HarnessSourceConfig.TYPE_INTEGRATION.equalsIgnoreCase(d.type()))
                    && autoDetectedNames.contains(d.suggestedName());
            if (!d.alreadyAttached() && !autoActive) unattached++;
            ObjectNode dn = discArr.addObject()
                    .put("suggestedName", d.suggestedName())
                    .put("type", d.type())
                    .put("ref", d.ref())
                    .put("mode", d.mode())
                    .put("detail", d.detail())
                    .put("alreadyAttached", d.alreadyAttached())
                    .put("autoDetected", autoActive);
            dn.set("components", MAPPER.valueToTree(d.components()));
        }
        out.put("discoveredUnattachedCount", unattached);
        return out;
    }

    public ObjectNode discover() throws IOException {
        HarnessSourceConfig cfg = loadConfigs().merged();
        List<HarnessSourceRegistry.DiscoveredBackend> discovered = registry.discover(cfg);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("count", discovered.size());
        ArrayNode arr = out.putArray("discovered");
        for (HarnessSourceRegistry.DiscoveredBackend d : discovered) {
            ObjectNode dn = arr.addObject()
                    .put("suggestedName", d.suggestedName())
                    .put("type", d.type())
                    .put("ref", d.ref())
                    .put("mode", d.mode())
                    .put("detail", d.detail())
                    .put("alreadyAttached", d.alreadyAttached());
            dn.set("components", MAPPER.valueToTree(d.components()));
        }
        return out;
    }

    public ObjectNode addSource(String name,
                                String type,
                                String ref,
                                String mode,
                                List<String> components,
                                Integer priority,
                                String prefix,
                                Boolean autoIncludeInSearch,
                                List<String> defaultWriteFor,
                                String description) throws IOException {
        return addSource(name, type, ref, mode, components, priority, prefix, autoIncludeInSearch,
                defaultWriteFor, description, null);
    }

    /**
     * Adds a source. {@code github-repo} sources are stored in the project's
     * {@code <project>/.kompile/config/sources.json} (a project store is required); every other
     * type goes to the global {@code sources.json}. {@code credential} names a stored
     * {@code github} credential and applies to {@code github-repo} only.
     */
    public ObjectNode addSource(String name,
                                String type,
                                String ref,
                                String mode,
                                List<String> components,
                                Integer priority,
                                String prefix,
                                Boolean autoIncludeInSearch,
                                List<String> defaultWriteFor,
                                String description,
                                String credential) throws IOException {
        if (!HarnessSourceConfig.isValidName(name)) {
            throw new IllegalArgumentException("Invalid source name: " + name + " (must match [a-zA-Z0-9][a-zA-Z0-9._-]{0,63})");
        }
        String normType = HarnessSourceConfig.normalizeType(type);
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("ref is required (peer name, blob store name, local directory path, "
                    + "external harness adapter id, or GitHub owner/repo)");
        }
        boolean githubRepo = HarnessSourceConfig.TYPE_GITHUB_REPO.equals(normType);
        String cleanCredential = credential == null || credential.isBlank() ? null : credential.trim();
        if (cleanCredential != null && !githubRepo) {
            throw new IllegalArgumentException("credential applies only to github-repo sources.");
        }
        String normMode = HarnessSourceConfig.normalizeMode(mode);
        if (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(normType)
                || HarnessSourceConfig.TYPE_GITHUB_RELEASES.equals(normType)
                || githubRepo
                || HarnessSourceConfig.TYPE_INTEGRATION.equals(normType)) {
            normMode = HarnessSourceConfig.MODE_READ_ONLY;
        }

        Configs configs = loadConfigs();
        HarnessSourceConfig cfg = githubRepo ? configs.writableProject() : configs.global();
        if (configs.merged().sources.containsKey(name) || cfg.sources.containsKey(name)) {
            throw new IllegalArgumentException("Source '" + name + "' already exists. Use configure to modify or remove first.");
        }

        HarnessSourceConfig.SourceEntry entry = new HarnessSourceConfig.SourceEntry();
        entry.enabled = true;
        entry.type = normType;
        entry.ref = ref.trim();
        entry.credential = cleanCredential;

        // Guard against attaching our own Kompile home directory or self-pointing peer as a source.
        if (HarnessSourceConfig.TYPE_LOCAL_DIR.equals(normType)) {
            Path targetDir = Path.of(entry.ref);
            if (KompileHomeIdentity.isSameKompileHome(kompileHome, targetDir)) {
                throw new IllegalArgumentException(
                        "Cannot attach '" + entry.ref + "' as a local-dir source: it resolves to this Kompile home directory (" + kompileHome + ").");
            }
        } else if (HarnessSourceConfig.TYPE_PEER.equals(normType)) {
            SyncPeerStore peerStore = new SyncPeerStore(kompileHome);
            peerStore.loadPeer(entry.ref).ifPresent(peerDoc -> {
                if (PeerIdentityGuard.isSelfPeer(kompileHome, peerDoc)) {
                    throw new IllegalArgumentException(
                            "Cannot attach peer '" + entry.ref + "' as a source: it points to this same Kompile home (self/duplicate instance).");
                }
            });
        }
        entry.mode = normMode;
        entry.priority = priority != null ? priority : 100;
        entry.prefix = prefix == null ? "" : prefix.trim();
        entry.autoIncludeInSearch = autoIncludeInSearch == null || autoIncludeInSearch;
        if (components != null && !components.isEmpty()) {
            entry.components = new ArrayList<>(HarnessComponent.parseSet(components).stream()
                    .map(HarnessComponent::id).toList());
        } else if (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(normType)) {
            entry.components = new ArrayList<>(List.of(HarnessComponent.TRANSCRIPTS.id()));
        } else if (HarnessSourceConfig.TYPE_GITHUB_RELEASES.equals(normType)) {
            entry.components = new ArrayList<>(List.of(HarnessComponent.EXTENSIONS.id()));
            if (autoIncludeInSearch == null) {
                entry.autoIncludeInSearch = false;
            }
        } else if (HarnessSourceConfig.TYPE_INTEGRATION.equals(normType)) {
            entry.components = new ArrayList<>(List.of(HarnessComponent.MEMORIES.id()));
        } else if (githubRepo) {
            entry.components = new ArrayList<>(HarnessComponent.defaultSet().stream()
                    .filter(c -> c != HarnessComponent.TRANSCRIPTS)
                    .map(HarnessComponent::id).toList());
        }
        if (defaultWriteFor != null && !defaultWriteFor.isEmpty()) {
            entry.defaultWriteFor = normalizeDefaultWriteFor(defaultWriteFor, entry);
        }
        entry.description = description;

        // Validate that the backend reference resolves before persisting.
        try (HarnessSource ignored = registry.open(name, entry)) {
            // Opened cleanly.
        }

        if (!entry.defaultWriteFor.isEmpty()) {
            clearDefaultWriteClaimsFromOthers(cfg, name, entry.defaultWriteFor);
        }
        cfg.sources.put(name, entry);
        Path configHome = githubRepo ? configs.projectDir() : kompileHome;
        cfg.save(configHome);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("action", "added")
                .put("configFile", HarnessSourceConfig.configFile(configHome).toString());
        out.set("source", entryToJson(name, entry).put("scope", githubRepo ? "project" : "global"));
        if (!entry.defaultWriteFor.isEmpty()) {
            out.put("offlineStorageNotice", activeRemoteStorageNotice(name, entry.defaultWriteFor));
        }
        return out;
    }

    public ObjectNode configureSource(String name, JsonNode updates) throws IOException {
        Configs configs = loadConfigs();
        boolean projectScoped = configs.isProject(name);
        HarnessSourceConfig cfg = projectScoped ? configs.writableProject() : configs.global();
        Path configHome = projectScoped ? configs.projectDir() : kompileHome;
        HarnessSourceConfig.SourceEntry entry = cfg.sources.get(name);
        if (entry == null) {
            throw new IllegalArgumentException("Unknown source: " + name);
        }
        List<String> changes = new ArrayList<>();
        if (updates.has("enabled")) {
            entry.enabled = updates.path("enabled").asBoolean();
            changes.add("enabled=" + entry.enabled);
        }
        if (updates.has("mode")) {
            entry.mode = HarnessSourceConfig.normalizeMode(updates.path("mode").asText());
            if (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(entry.type) || isGitHubRepo(entry.type)) {
                entry.mode = HarnessSourceConfig.MODE_READ_ONLY;
            }
            if (!entry.allowsWrite() && entry.defaultWriteFor != null && !entry.defaultWriteFor.isEmpty()) {
                entry.defaultWriteFor = new ArrayList<>();
                changes.add("defaultWriteFor=[]");
            }
            changes.add("mode=" + entry.mode);
        }
        if (updates.has("priority")) {
            entry.priority = updates.path("priority").asInt(100);
            changes.add("priority=" + entry.priority);
        }
        if (updates.has("prefix")) {
            entry.prefix = updates.path("prefix").asText("").trim();
            changes.add("prefix=" + entry.prefix);
        }
        if (updates.has("autoIncludeInSearch")) {
            entry.autoIncludeInSearch = updates.path("autoIncludeInSearch").asBoolean(true);
            changes.add("autoIncludeInSearch=" + entry.autoIncludeInSearch);
        }
        if (updates.has("description")) {
            entry.description = updates.path("description").asText(null);
            changes.add("description updated");
        }
        if (updates.has("credential")) {
            if (!isGitHubRepo(entry.type)) {
                throw new IllegalArgumentException("credential applies only to github-repo sources.");
            }
            String credential = updates.path("credential").asText("").trim();
            entry.credential = credential.isEmpty() ? null : credential;
            try (HarnessSource ignored = registry.open(name, entry)) {
                // A named credential that does not exist fails closed here, before saving.
            }
            changes.add("credential=" + (entry.credential == null ? "(default)" : entry.credential));
        }
        if (updates.has("components")) {
            List<String> parsed = readStringList(updates.path("components"));
            entry.components = new ArrayList<>(HarnessComponent.parseSet(parsed).stream()
                    .map(HarnessComponent::id).toList());
            changes.add("components=" + entry.components);
        }
        if (updates.has("defaultWriteFor")) {
            List<String> parsed = readStringList(updates.path("defaultWriteFor"));
            entry.defaultWriteFor = normalizeDefaultWriteFor(parsed, entry);
            if (!entry.defaultWriteFor.isEmpty()) {
                clearDefaultWriteClaimsFromOthers(cfg, name, entry.defaultWriteFor);
            }
            changes.add("defaultWriteFor=" + entry.defaultWriteFor);
        }
        cfg.save(configHome);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("action", "configured");
        out.set("changes", MAPPER.valueToTree(changes));
        out.set("source", entryToJson(name, entry).put("scope", projectScoped ? "project" : "global"));
        if (updates.has("defaultWriteFor") && !entry.defaultWriteFor.isEmpty()) {
            out.put("offlineStorageNotice", activeRemoteStorageNotice(name, entry.defaultWriteFor));
        }
        return out;
    }

    public ObjectNode removeSource(String name) throws IOException {
        Configs configs = loadConfigs();
        boolean projectScoped = configs.isProject(name);
        HarnessSourceConfig cfg = projectScoped ? configs.writableProject() : configs.global();
        if (cfg.sources.remove(name) == null) {
            throw new IllegalArgumentException("Unknown source: " + name);
        }
        cfg.save(projectScoped ? configs.projectDir() : kompileHome);
        return MAPPER.createObjectNode().put("ok", true).put("removed", name)
                .put("scope", projectScoped ? "project" : "global");
    }

    /** Automatically attaches all discovered unattached peers, blob stores, and external harnesses. */
    public ObjectNode autoAttach(boolean dryRun, boolean confirmed) throws IOException {
        if (!dryRun && !confirmed) {
            throw new IllegalArgumentException("Explicit operator authorization required: confirmed=true (or use dryRun=true to preview).");
        }
        HarnessSourceConfig cfg = HarnessSourceConfig.load(kompileHome);
        List<HarnessSourceRegistry.DiscoveredBackend> discovered = registry.discover(cfg);
        ArrayNode attached = MAPPER.createArrayNode();
        for (HarnessSourceRegistry.DiscoveredBackend d : discovered) {
            if (d.alreadyAttached()) continue;
            String name = uniqueName(cfg, d.suggestedName());
            HarnessSourceConfig.SourceEntry entry = new HarnessSourceConfig.SourceEntry();
            entry.enabled = true;
            entry.type = d.type();
            entry.ref = d.ref();
            entry.mode = d.mode();
            entry.components = new ArrayList<>(d.components());
            entry.description = d.detail();
            entry.autoIncludeInSearch = true;
            if (!dryRun) {
                cfg.sources.put(name, entry);
            }
            attached.add(entryToJson(name, entry));
        }
        if (!dryRun && !attached.isEmpty()) {
            cfg.save(kompileHome);
        }
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", true)
                .put("dryRun", dryRun)
                .put("attachedCount", attached.size());
        out.set("attached", attached);
        return out;
    }

    public ObjectNode test(String nameOrAll) throws IOException {
        HarnessSourceConfig cfg = loadConfigs().merged();
        Map<String, String> openErrors = new LinkedHashMap<>();
        Map<String, HarnessSource> opened = registry.openMatching(cfg, nameOrAll, null, false, openErrors);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true);
        ArrayNode results = out.putArray("results");
        boolean allOk = openErrors.isEmpty();
        try {
            for (Map.Entry<String, HarnessSource> e : opened.entrySet()) {
                ObjectNode h = e.getValue().health();
                if (!h.path("ok").asBoolean(false)) allOk = false;
                results.add(h);
            }
            for (Map.Entry<String, String> err : openErrors.entrySet()) {
                results.addObject()
                        .put("id", err.getKey())
                        .put("ok", false)
                        .put("error", err.getValue());
            }
        } finally {
            closeAll(opened);
        }
        out.put("ok", allOk);
        return out;
    }

    /**
     * Federated search across optional local Kompile home AND all matching enabled sources
     * (mixing TLS peers, blob stores, local dirs, and external harnesses simultaneously).
     */
    public ObjectNode search(String query,
                             Set<HarnessComponent> components,
                             String sourceFilter,
                             boolean includeLocal,
                             boolean onlyAutoSearch,
                             int limit) throws IOException {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query must not be empty");
        }
        Set<HarnessComponent> wanted = (components == null || components.isEmpty())
                ? HarnessComponent.defaultSet()
                : components;
        int cap = limit <= 0 ? 25 : Math.min(limit, 200);

        HarnessSourceConfig cfg = loadConfigs().merged();
        Map<String, String> errors = new LinkedHashMap<>();
        Map<String, HarnessSource> opened = registry.openMatching(cfg, sourceFilter, wanted, onlyAutoSearch, errors);

        List<HarnessSource.SourceHit> hits = new ArrayList<>();
        List<String> sourcesQueried = new ArrayList<>();

        try {
            if (includeLocal) {
                sourcesQueried.add("local");
                try {
                    hits.addAll(registry.localHomeSource().search(query, wanted, cap));
                } catch (Exception e) {
                    errors.put("local", e.getMessage() != null ? e.getMessage() : e.toString());
                }
            }
            if (!opened.isEmpty()) {
                int threads = Math.min(opened.size(), 4);
                ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
                    Thread t = new Thread(r, "kompile-source-search");
                    t.setDaemon(true);
                    return t;
                });
                try {
                    Map<String, Future<List<HarnessSource.SourceHit>>> futures = new LinkedHashMap<>();
                    for (Map.Entry<String, HarnessSource> e : opened.entrySet()) {
                        if (!e.getValue().isReadable()) continue;
                        sourcesQueried.add(e.getKey());
                        Callable<List<HarnessSource.SourceHit>> task = () -> e.getValue().search(query, wanted, cap);
                        futures.put(e.getKey(), pool.submit(task));
                    }
                    for (Map.Entry<String, Future<List<HarnessSource.SourceHit>>> f : futures.entrySet()) {
                        try {
                            hits.addAll(f.getValue().get(SOURCE_QUERY_TIMEOUT_SECONDS, TimeUnit.SECONDS));
                        } catch (Exception ex) {
                            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                            errors.put(f.getKey(), cause.getMessage() != null ? cause.getMessage() : cause.toString());
                        }
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        } finally {
            closeAll(opened);
        }

        hits.sort(Comparator.comparingDouble(HarnessSource.SourceHit::score).reversed()
                .thenComparing(HarnessSource.SourceHit::sourceId)
                .thenComparing(HarnessSource.SourceHit::path));
        if (hits.size() > cap) {
            hits = hits.subList(0, cap);
        }

        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", true)
                .put("query", query)
                .put("hitCount", hits.size());
        out.set("components", MAPPER.valueToTree(wanted.stream().map(HarnessComponent::id).toList()));
        out.set("sourcesQueried", MAPPER.valueToTree(sourcesQueried));
        if (!errors.isEmpty()) {
            out.set("sourceErrors", MAPPER.valueToTree(errors));
        }
        ArrayNode hitArr = out.putArray("hits");
        for (HarnessSource.SourceHit h : hits) {
            hitArr.addObject()
                    .put("source", h.sourceId())
                    .put("sourceType", h.sourceType())
                    .put("component", h.component().id())
                    .put("path", h.path())
                    .put("title", h.title())
                    .put("snippet", h.snippet())
                    .put("line", h.line())
                    .put("score", h.score())
                    .put("scope", h.scope());
        }
        return out;
    }

    public ObjectNode listItems(String sourceId, HarnessComponent component, String prefix) throws IOException {
        return listItems(sourceId, component, prefix, null, 0, 0);
    }

    public ObjectNode listItems(String sourceId, HarnessComponent component, String prefix,
                                String query, int offset, int limit) throws IOException {
        try (HarnessSource src = openOne(sourceId)) {
            List<HarnessSource.SourceItem> items = new ArrayList<>(src.list(component, prefix));
            String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
            if (!q.isEmpty()) {
                items.removeIf(i -> i.path() == null || !i.path().toLowerCase(Locale.ROOT).contains(q));
            }
            if (component == HarnessComponent.TRANSCRIPTS) {
                items.sort(Comparator.comparing(HarnessSource.SourceItem::modifiedAt,
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(HarnessSource.SourceItem::path, Comparator.nullsLast(String::compareTo)));
            } else {
                items.sort(Comparator.comparing(HarnessSource.SourceItem::path, Comparator.nullsLast(String::compareTo)));
            }
            int totalCount = items.size();
            int safeOffset = Math.max(0, Math.min(offset, totalCount));
            int effectiveLimit = limit > 0 ? Math.min(limit, 500) : 0;
            int end = effectiveLimit > 0 ? Math.min(totalCount, safeOffset + effectiveLimit) : totalCount;
            List<HarnessSource.SourceItem> page = items.subList(safeOffset, end);

            ObjectNode out = MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("source", src.id())
                    .put("sourceType", src.type())
                    .put("component", component.id())
                    .put("totalCount", totalCount)
                    .put("offset", safeOffset)
                    .put("limit", effectiveLimit)
                    .put("count", page.size())
                    .put("hasMore", end < totalCount);
            ArrayNode arr = out.putArray("items");
            for (HarnessSource.SourceItem i : page) {
                arr.addObject()
                        .put("path", i.path())
                        .put("size", i.size())
                        .put("modifiedAt", i.modifiedAt() != null ? i.modifiedAt().toString() : "")
                        .put("sha256", i.sha256() == null ? "" : i.sha256())
                        .put("scope", i.scope() == null ? "" : i.scope());
            }
            return out;
        }
    }

    public ObjectNode read(String sourceId, HarnessComponent component, String path, int offset, int limit) throws IOException {
        try (HarnessSource src = openOne(sourceId)) {
            HarnessSource.SourceContent c = src.read(component, path, offset, limit);
            return MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("source", c.sourceId())
                    .put("sourceType", c.sourceType())
                    .put("component", c.component().id())
                    .put("path", c.path())
                    .put("offset", c.offset())
                    .put("returnedLines", c.returnedLines())
                    .put("totalLines", c.totalLines())
                    .put("truncated", c.truncated())
                    .put("content", c.content());
        }
    }

    public ObjectNode write(String sourceId, HarnessComponent component, String path, String content) throws IOException {
        try (HarnessSource src = openOne(sourceId)) {
            HarnessSource.SourceItem written = src.write(component, path, content);
            return MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("source", written.sourceId())
                    .put("sourceType", written.sourceType())
                    .put("component", written.component().id())
                    .put("path", written.path())
                    .put("size", written.size())
                    .put("sha256", written.sha256() == null ? "" : written.sha256());
        }
    }

    public ObjectNode deleteItem(String sourceId, HarnessComponent component, String path) throws IOException {
        try (HarnessSource src = openOne(sourceId)) {
            boolean deleted = src.delete(component, path);
            return MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("source", src.id())
                    .put("component", component.id())
                    .put("path", path)
                    .put("deleted", deleted);
        }
    }

    /**
     * Pulls (imports) selected harness components from ANY configured source (peer, blob store,
     * local dir, or external harness) into the local Kompile home.
     */
    public ObjectNode pull(String sourceId,
                           Set<HarnessComponent> components,
                           List<String> filterPaths,
                           boolean dryRun,
                           boolean confirmed) throws IOException {
        if (!dryRun && !confirmed) {
            throw new IllegalArgumentException("Explicit operator authorization required: confirmed=true (or use dryRun=true to preview).");
        }
        Configs configs = loadConfigs();
        // A project-scoped source pulls into the project store, where project memory, skills and
        // agents are read from; every other source pulls into this Kompile home.
        boolean projectScoped = configs.isProject(sourceId);
        Path targetHome = projectScoped ? configs.projectDir() : kompileHome;
        LocalDirHarnessSource local = projectScoped
                ? registry.projectStoreSource().orElseThrow()
                : registry.localHomeSource();
        try (HarnessSource src = openOne(configs, sourceId)) {
            if (!src.isReadable()) {
                throw new UnsupportedOperationException("Source '" + src.id() + "' is write-only.");
            }
            boolean explicitComponents = components != null && !components.isEmpty();
            Set<HarnessComponent> targetComps = explicitComponents
                    ? components
                    : src.supportedComponents();
            ArrayNode transferred = MAPPER.createArrayNode();
            ArrayNode skipped = MAPPER.createArrayNode();
            boolean pulledMemories = false;
            for (HarnessComponent comp : targetComps) {
                if (!src.supportedComponents().contains(comp)) continue;
                List<HarnessSource.SourceItem> items;
                try {
                    items = src.list(comp, "");
                } catch (IOException | IllegalArgumentException ex) {
                    if (!explicitComponents && isUnexposedPeerComponentError(ex)) {
                        skipped.add(comp.id());
                        continue;
                    }
                    throw ex;
                }
                for (HarnessSource.SourceItem item : items) {
                    if (filterPaths != null && !filterPaths.isEmpty() && !filterPaths.contains(item.path())) {
                        continue;
                    }
                    String destPath = normalizeLocalDestPath(src, comp, item.path());
                    if (!dryRun) {
                        HarnessSource.SourceContent full = readAllLines(src, comp, item.path());
                        local.write(comp, destPath, full.content());
                        if (comp == HarnessComponent.MEMORIES) {
                            pulledMemories = true;
                        }
                    }
                    transferred.addObject()
                            .put("component", comp.id())
                            .put("sourcePath", item.path())
                            .put("localPath", destPath)
                            .put("action", dryRun ? "plan_pull" : "pulled");
                }
            }
            if (!dryRun && pulledMemories) {
                MemoryTool.reconcileIndexBestEffort(targetHome.resolve(HarnessComponent.MEMORIES.localDirName()));
            }
            ObjectNode out = MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("direction", "pull")
                    .put("source", src.id())
                    .put("sourceType", src.type())
                    .put("target", targetHome.toString())
                    .put("dryRun", dryRun)
                    .put("itemCount", transferred.size());
            out.set("items", transferred);
            if (!skipped.isEmpty()) {
                out.set("skippedComponents", skipped);
            }
            return out;
        }
    }

    /**
     * Pushes (exports) selected harness components from local Kompile home to ANY writable source
     * (blob store, local dir, or writable TLS peer).
     */
    public ObjectNode push(String sourceId,
                           Set<HarnessComponent> components,
                           List<String> filterPaths,
                           boolean dryRun,
                           boolean confirmed) throws IOException {
        if (!dryRun && !confirmed) {
            throw new IllegalArgumentException("Explicit operator authorization required: confirmed=true (or use dryRun=true to preview).");
        }
        LocalDirHarnessSource local = registry.localHomeSource();
        try (HarnessSource dst = openOne(sourceId)) {
            if (!dst.isWritable()) {
                throw new UnsupportedOperationException("Source '" + dst.id() + "' is read-only.");
            }
            boolean explicitComponents = components != null && !components.isEmpty();
            Set<HarnessComponent> targetComps = explicitComponents
                    ? components
                    : dst.supportedComponents();
            ArrayNode transferred = MAPPER.createArrayNode();
            ArrayNode skipped = MAPPER.createArrayNode();
            for (HarnessComponent comp : targetComps) {
                if (!dst.supportedComponents().contains(comp)) continue;
                List<HarnessSource.SourceItem> items = local.list(comp, "");
                boolean skippedComp = false;
                for (HarnessSource.SourceItem item : items) {
                    if (filterPaths != null && !filterPaths.isEmpty() && !filterPaths.contains(item.path())) {
                        continue;
                    }
                    if (!dryRun) {
                        HarnessSource.SourceContent full = readAllLines(local, comp, item.path());
                        try {
                            dst.write(comp, item.path(), full.content());
                        } catch (IOException | IllegalArgumentException ex) {
                            if (!explicitComponents && isUnexposedPeerComponentError(ex)) {
                                skipped.add(comp.id());
                                skippedComp = true;
                                break;
                            }
                            throw ex;
                        }
                    }
                    transferred.addObject()
                            .put("component", comp.id())
                            .put("path", item.path())
                            .put("action", dryRun ? "plan_push" : "pushed");
                }
                if (skippedComp) continue;
            }
            ObjectNode out = MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("direction", "push")
                    .put("source", dst.id())
                    .put("sourceType", dst.type())
                    .put("dryRun", dryRun)
                    .put("itemCount", transferred.size());
            out.set("items", transferred);
            if (!skipped.isEmpty()) {
                out.set("skippedComponents", skipped);
            }
            return out;
        }
    }

    /** Resolves the configured default write source for a component, if any (null = local disk default). */
    public String defaultWriteSourceFor(HarnessComponent component) throws IOException {
        if (component == null || !Files.isRegularFile(HarnessSourceConfig.configFile(kompileHome))) {
            return null;
        }
        HarnessSourceConfig cfg = HarnessSourceConfig.load(kompileHome);
        String bestName = null;
        int bestPriority = Integer.MAX_VALUE;
        for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : cfg.sources.entrySet()) {
            HarnessSourceConfig.SourceEntry se = e.getValue();
            if (se == null || !se.allowsWrite() || se.defaultWriteFor == null) continue;
            if (se.defaultWriteFor.stream().anyMatch(c -> component.id().equalsIgnoreCase(c))) {
                if (bestName == null || se.priority < bestPriority) {
                    bestName = e.getKey();
                    bestPriority = se.priority;
                }
            }
        }
        return bestName;
    }

    /** Convenience lookup returning the configured remote write override for {@code component}, or null for local disk. */
    public static String resolveDefaultWriteSource(Path kompileHome, HarnessComponent component) {
        if (kompileHome == null || component == null) return null;
        try {
            return new HarnessSourceService(kompileHome, null).defaultWriteSourceFor(component);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Actionable fail-closed guidance when a configured remote write target is unreachable or rejects a write. */
    public static String offlineStorageGuidance(HarnessComponent component, String sourceId, String detail) {
        String comp = component != null ? component.id() : "component";
        String reason = (detail == null || detail.isBlank()) ? "target unavailable" : detail.trim();
        return "Remote write target '" + sourceId + "' for '" + comp + "' failed (" + reason + "). "
                + "Local fallback is disabled while a remote write override is active. "
                + "For offline chat (for example with a local model), switch storage back to local with: "
                + "`kompile sources config " + sourceId + " default_write_for=none` "
                + "(or pass `source=local` for a one-off local write).";
    }

    public static String activeRemoteStorageNotice(String sourceId, List<String> components) {
        return "Remote write override active: " + String.join(", ", components) + " -> source '" + sourceId
                + "' (reduces local disk usage on this host; transcripts offload on session close and prune locally). "
                + "If you want offline chat (for example with a local model), switch storage back to local via "
                + "Sources & Peers or `kompile sources config " + sourceId + " default_write_for=none`.";
    }

    private static String activeRemoteStorageNotice(ObjectNode defaultWriteTargets) {
        List<String> pairs = new ArrayList<>();
        defaultWriteTargets.fields().forEachRemaining(e -> pairs.add(e.getKey() + " -> " + e.getValue().asText()));
        return "Remote write overrides active (" + String.join(", ", pairs)
                + "). Writes route to the remote source instead of local disk (transcripts offload on session close and prune locally). "
                + "If you need offline chat (for example with a local model), reconfigure storage back to local via "
                + "Sources & Peers or `kompile sources config <source> default_write_for=none`.";
    }

    private static List<String> normalizeDefaultWriteFor(List<String> raw, HarnessSourceConfig.SourceEntry entry) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> filtered = new ArrayList<>();
        for (String item : raw) {
            if (item == null) continue;
            String trimmed = item.trim();
            if (trimmed.isEmpty() || "none".equalsIgnoreCase(trimmed) || "local".equalsIgnoreCase(trimmed)
                    || "off".equalsIgnoreCase(trimmed) || "clear".equalsIgnoreCase(trimmed)) {
                continue;
            }
            filtered.add(trimmed);
        }
        if (filtered.isEmpty()) {
            return new ArrayList<>();
        }
        if (HarnessSourceConfig.MODE_READ_ONLY.equalsIgnoreCase(entry.mode)
                || HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equalsIgnoreCase(entry.type)
                || HarnessSourceConfig.TYPE_GITHUB_RELEASES.equalsIgnoreCase(entry.type)) {
            throw new IllegalArgumentException(
                    "Cannot set defaultWriteFor on read-only source (mode=" + entry.mode + ", type=" + entry.type
                            + "). Switch mode to read-write or write-only first.");
        }
        List<String> parsed = HarnessComponent.parseSet(filtered).stream().map(HarnessComponent::id).toList();
        // Ensure claimed write components are also enabled on the source.
        if (entry.components == null) {
            entry.components = new ArrayList<>();
        }
        for (String comp : parsed) {
            if (entry.components.stream().noneMatch(c -> c.equalsIgnoreCase(comp))) {
                entry.components.add(comp);
            }
        }
        return new ArrayList<>(parsed);
    }

    private static void clearDefaultWriteClaimsFromOthers(HarnessSourceConfig cfg, String ownerName, List<String> claimed) {
        if (claimed == null || claimed.isEmpty()) return;
        for (Map.Entry<String, HarnessSourceConfig.SourceEntry> other : cfg.sources.entrySet()) {
            if (ownerName.equals(other.getKey())) continue;
            HarnessSourceConfig.SourceEntry se = other.getValue();
            if (se == null || se.defaultWriteFor == null || se.defaultWriteFor.isEmpty()) continue;
            se.defaultWriteFor.removeIf(c -> claimed.stream().anyMatch(x -> x.equalsIgnoreCase(c)));
        }
    }

    public static String formatStatusText(ObjectNode status) {
        StringBuilder sb = new StringBuilder();
        sb.append("Harness Sources (").append(status.path("configFile").asText()).append(")\n");
        JsonNode sources = status.path("sources");
        if (!sources.isArray() || sources.isEmpty()) {
            sb.append("  No configured sources yet.\n");
        } else {
            for (JsonNode s : sources) {
                String writeTag = (s.has("defaultWriteFor") && s.path("defaultWriteFor").isArray()
                        && !s.path("defaultWriteFor").isEmpty())
                        ? " defaultWriteFor=" + s.path("defaultWriteFor") : "";
                String autoTag = s.path("autoDetected").asBoolean(false) ? " (auto-detected)" : "";
                sb.append(String.format(Locale.ROOT, "  - %-18s [%-16s | %-10s | p=%d] ref=%s components=%s%s%s%s%n",
                        s.path("name").asText(),
                        s.path("type").asText(),
                        s.path("mode").asText(),
                        s.path("priority").asInt(100),
                        s.path("ref").asText(),
                        s.path("components"),
                        writeTag,
                        autoTag,
                        s.path("enabled").asBoolean(true) ? "" : " (disabled)"));
            }
        }
        String notice = status.path("offlineStorageNotice").asText("");
        if (!notice.isBlank()) {
            sb.append("\nNote: ").append(notice).append('\n');
        }
        int unattached = status.path("discoveredUnattachedCount").asInt(0);
        if (unattached > 0) {
            sb.append("\nDiscovered attachable backends (").append(unattached).append(" unattached):\n");
            for (JsonNode d : status.path("discovered")) {
                if (d.path("alreadyAttached").asBoolean(false) || d.path("autoDetected").asBoolean(false)) continue;
                sb.append("  + ").append(d.path("suggestedName").asText())
                        .append(" (type=").append(d.path("type").asText())
                        .append(", ref=").append(d.path("ref").asText()).append(") — ")
                        .append(d.path("detail").asText()).append('\n');
            }
            sb.append("  Run `/sources auto-attach --yes` or `kompile sources auto-attach --yes` to attach all.\n");
        }
        return sb.toString();
    }

    public static String formatSearchText(ObjectNode searchRes) {
        StringBuilder sb = new StringBuilder();
        sb.append("Source search for \"").append(searchRes.path("query").asText()).append("\" — ")
                .append(searchRes.path("hitCount").asInt()).append(" hit(s) across ")
                .append(searchRes.path("sourcesQueried")).append('\n');
        for (JsonNode h : searchRes.path("hits")) {
            sb.append("  [").append(h.path("source").asText()).append(" (").append(h.path("sourceType").asText())
                    .append(") ").append(h.path("component").asText()).append("] ")
                    .append(h.path("path").asText()).append(':').append(h.path("line").asInt(1))
                    .append(" — ").append(h.path("title").asText()).append('\n');
            String snippet = h.path("snippet").asText("");
            if (!snippet.isEmpty()) {
                sb.append("     ").append(snippet).append('\n');
            }
        }
        if (searchRes.has("sourceErrors") && searchRes.path("sourceErrors").size() > 0) {
            sb.append("\nSource notes:\n");
            searchRes.path("sourceErrors").fields().forEachRemaining(e ->
                    sb.append("  - ").append(e.getKey()).append(": ").append(e.getValue().asText()).append('\n'));
        }
        return sb.toString();
    }

    private HarnessSource openOne(String sourceId) throws IOException {
        return openOne(loadConfigs(), sourceId);
    }

    private HarnessSource openOne(Configs configs, String sourceId) throws IOException {
        if ("local".equalsIgnoreCase(sourceId)) {
            return registry.localHomeSource();
        }
        HarnessSourceConfig cfg = configs.merged();
        HarnessSourceConfig.SourceEntry entry = cfg.sources.get(sourceId);
        if (entry == null) {
            Map<String, HarnessSourceConfig.SourceEntry> effective = registry.effectiveSources(cfg);
            entry = effective.get(sourceId);
            if (entry == null) {
                throw new IllegalArgumentException("Unknown source: " + sourceId
                        + " (available: " + effective.keySet() + ")");
            }
        }
        return registry.open(sourceId, entry);
    }

    private static HarnessSource.SourceContent readAllLines(HarnessSource src,
                                                            HarnessComponent comp,
                                                            String path) throws IOException {
        StringBuilder sb = new StringBuilder();
        int offset = 1;
        int totalLines = 0;
        while (true) {
            HarnessSource.SourceContent page = src.read(comp, path, offset, SourceTextSupport.MAX_READ_LIMIT);
            totalLines = page.totalLines();
            if (!sb.isEmpty() && !page.content().isEmpty()) {
                sb.append('\n');
            }
            sb.append(page.content());
            if (!page.truncated() || page.returnedLines() <= 0) {
                break;
            }
            offset += page.returnedLines();
        }
        return new HarnessSource.SourceContent(src.id(), src.type(), comp, path, sb.toString(), 1, totalLines, totalLines, false);
    }

    private static String normalizeLocalDestPath(HarnessSource src, HarnessComponent comp, String sourcePath) {
        if (comp == HarnessComponent.TRANSCRIPTS) {
            String clean = sourcePath.replace('\\', '/');
            if (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(src.type())) {
                String safe = clean.replaceAll("[^a-zA-Z0-9._-]+", "_");
                return "imported-" + HarnessSourceRegistry.sanitizeName(src.id()) + "-" + safe + ".txt";
            }
            if (!clean.endsWith(".txt")) {
                return clean + ".txt";
            }
            return clean;
        }
        if (comp == HarnessComponent.MEMORIES
                && (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(src.type())
                || HarnessSourceConfig.TYPE_INTEGRATION.equals(src.type()))) {
            String clean = sourcePath.replace('\\', '/');
            String safe = clean.replaceAll("[^a-zA-Z0-9._-]+", "_")
                    .replaceAll("^_+", "")
                    .replaceAll("_+$", "");
            if (safe.isEmpty()) safe = "memory";
            if (!safe.toLowerCase(Locale.ROOT).endsWith(".md")) {
                safe = safe + ".md";
            }
            return "imported-" + HarnessSourceRegistry.sanitizeName(src.id()) + "-" + safe;
        }
        return sourcePath;
    }

    private static String uniqueName(HarnessSourceConfig cfg, String base) {
        if (!cfg.sources.containsKey(base)) return base;
        for (int i = 2; i < 100; i++) {
            String candidate = base + "-" + i;
            if (!cfg.sources.containsKey(candidate)) return candidate;
        }
        return base + "-" + System.currentTimeMillis();
    }

    private static ObjectNode entryToJson(String name, HarnessSourceConfig.SourceEntry e) {
        return entryToJson(name, e, false);
    }

    private static ObjectNode entryToJson(String name, HarnessSourceConfig.SourceEntry e, boolean autoDetected) {
        ObjectNode o = MAPPER.createObjectNode()
                .put("name", name)
                .put("enabled", e.enabled)
                .put("type", e.type == null ? "" : e.type)
                .put("ref", e.ref == null ? "" : e.ref)
                .put("mode", e.mode == null ? HarnessSourceConfig.MODE_READ_WRITE : e.mode)
                .put("priority", e.priority)
                .put("autoIncludeInSearch", e.autoIncludeInSearch)
                .put("autoDetected", autoDetected);
        if (e.prefix != null && !e.prefix.isEmpty()) o.put("prefix", e.prefix);
        if (e.description != null && !e.description.isEmpty()) o.put("description", e.description);
        if (e.credential != null && !e.credential.isEmpty()) o.put("credential", e.credential);
        o.set("components", MAPPER.valueToTree(e.components));
        if (e.defaultWriteFor != null && !e.defaultWriteFor.isEmpty()) {
            o.set("defaultWriteFor", MAPPER.valueToTree(e.defaultWriteFor));
        }
        return o;
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || node.isNull()) return out;
        if (node.isArray()) {
            node.forEach(n -> {
                String v = n.asText("").trim();
                if (!v.isEmpty()) out.add(v);
            });
        } else if (node.isTextual()) {
            for (String part : node.asText().split("[,\\s]+")) {
                if (!part.isBlank()) out.add(part.trim());
            }
        }
        return out;
    }

    private static boolean isUnexposedPeerComponentError(Exception ex) {
        String msg = ex == null || ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("component not exposed")
                || msg.contains("component not allowed")
                || msg.contains("does not enable component");
    }

    private static void closeAll(Map<String, HarnessSource> opened) {
        for (HarnessSource s : opened.values()) {
            try {
                s.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
        }
    }
}
