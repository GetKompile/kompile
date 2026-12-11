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
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import ai.kompile.cli.main.chat.tools.DraftTool;
import ai.kompile.cli.main.chat.tools.ExternalHarnessMemoryDiscovery;
import ai.kompile.cli.main.github.GitHubApiClient;
import ai.kompile.cli.main.sync.PeerIdentityGuard;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncPeerStore;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves {@link HarnessSourceConfig} entries into live {@link HarnessSource} instances and
 * discovers attachable backends across TLS peers, configured blob stores, and external CLI harnesses.
 */
public final class HarnessSourceRegistry {

    public record DiscoveredBackend(
            String suggestedName,
            String type,
            String ref,
            String mode,
            List<String> components,
            String detail,
            boolean alreadyAttached) { }

    private final Path kompileHome;
    private final Path workDir;
    private final ExternalHarnessMemoryDiscovery memoryDiscovery;

    public HarnessSourceRegistry(Path kompileHome, Path workDir) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workDir = workDir != null ? workDir.toAbsolutePath().normalize()
                : Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        this.memoryDiscovery = buildMemoryDiscovery(this.kompileHome);
    }

    static ExternalHarnessMemoryDiscovery buildMemoryDiscovery(Path kompileHome) {
        Path defaultUserHome = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        Path normalizedHome = kompileHome == null
                ? defaultUserHome.resolve(".kompile")
                : kompileHome.toAbsolutePath().normalize();
        Path defaultKompileHome = defaultUserHome.resolve(".kompile").toAbsolutePath().normalize();
        Path resolvedUserHome;
        if (normalizedHome.equals(defaultKompileHome)) {
            resolvedUserHome = defaultUserHome;
        } else if (normalizedHome.getParent() != null) {
            resolvedUserHome = normalizedHome.getParent().toAbsolutePath().normalize();
        } else {
            resolvedUserHome = normalizedHome;
        }
        // Only inherit host env overrides when running against the host's own user home.
        Map<String, String> env = resolvedUserHome.equals(defaultUserHome) ? System.getenv() : Map.of();
        return ExternalHarnessMemoryDiscovery.forUserHome(resolvedUserHome, env);
    }

    public ExternalHarnessMemoryDiscovery memoryDiscovery() {
        return memoryDiscovery;
    }

    public Path kompileHome() {
        return kompileHome;
    }

    public HarnessSource open(String name, HarnessSourceConfig.SourceEntry entry) throws IOException {
        if (entry == null) {
            throw new IllegalArgumentException("Unknown source: " + name);
        }
        String type = HarnessSourceConfig.normalizeType(entry.type);
        Set<HarnessComponent> comps = entry.componentSet();
        boolean readable = entry.allowsRead();
        boolean writable = entry.allowsWrite();

        return switch (type) {
            case HarnessSourceConfig.TYPE_PEER -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException("Peer source '" + name + "' requires ref=<peer-name>");
                }
                yield new PeerHarnessSource(name, entry.ref.trim(), kompileHome, workDir, comps, readable, writable);
            }
            case HarnessSourceConfig.TYPE_BLOB_STORE -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException("Blob-store source '" + name + "' requires ref=<blob-store-name>");
                }
                BlobStoreConfig blobCfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
                BlobStoreConfig.StoreEntry storeEntry = blobCfg.stores.get(entry.ref.trim());
                if (storeEntry == null) {
                    throw new IllegalArgumentException("Blob store '" + entry.ref.trim()
                            + "' not found in blob-store.json. Configure it first with /blob-store add.");
                }
                ArchiveBlobStore store = new BlobStoreRegistry(kompileHome).open(entry.ref.trim(), storeEntry);
                yield new BlobStoreHarnessSource(
                        name, entry.ref.trim(), kompileHome, blobCfg, store,
                        entry.prefix, comps, readable, writable);
            }
            case HarnessSourceConfig.TYPE_LOCAL_DIR -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException("Local-dir source '" + name + "' requires ref=<directory-path>");
                }
                Path dir = Path.of(expandTilde(entry.ref.trim()));
                if (entry.prefix != null && !entry.prefix.isBlank()) {
                    dir = dir.resolve(entry.prefix.trim());
                }
                yield new LocalDirHarnessSource(name, dir, comps, readable, writable);
            }
            case HarnessSourceConfig.TYPE_EXTERNAL_HARNESS -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException("External-harness source '" + name + "' requires ref=<adapter-id>");
                }
                String rawRef = entry.ref.trim();
                String harnessId = ExternalHarnessMemoryDiscovery.normalizeHarness(rawRef);
                ChatSourceAdapter adapter = findChatAdapter(rawRef, harnessId).orElse(null);
                if (adapter == null && !ExternalHarnessMemoryDiscovery.isKnownHarness(harnessId)) {
                    throw new IllegalArgumentException("Unknown external harness adapter: " + rawRef);
                }
                yield new ExternalHarnessChatSource(name, harnessId, adapter, memoryDiscovery, workDir);
            }
            case HarnessSourceConfig.TYPE_GITHUB_RELEASES -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException("GitHub releases source '" + name + "' requires ref=<owner>/<repo>");
                }
                yield new GitHubReleasesHarnessSource(name, entry.ref.trim(), readable);
            }
            case HarnessSourceConfig.TYPE_GITHUB_REPO -> {
                GitHubRepoHarnessSource.RepoRef repoRef = GitHubRepoHarnessSource.RepoRef.parse(entry.ref, entry.prefix);
                GitHubApiClient client = GitHubApiClient.open(entry.credential, false);
                yield new GitHubRepoHarnessSource(name, repoRef, comps, readable, client, githubCacheRoot());
            }
            case HarnessSourceConfig.TYPE_INTEGRATION -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException(
                            "Integration source '" + name + "' requires ref=<provider>[:<locator>] (e.g. obsidian:work, reddit:r/LocalLLaMA, notion:<id>)");
                }
                yield new IntegrationHarnessSource(name, entry.ref.trim(), kompileHome, workDir, readable);
            }
            default -> throw new IllegalArgumentException("Unsupported source type: " + type);
        };
    }

    /**
     * Returns configured sources plus auto-detected, read-only external harness sources
     * (Hermes, Claude Code, Codex, Antigravity, Gemini, Qwen, OpenCode, and any detected
     * transcript adapters) and configured/connected workspace integrations (Obsidian vaults,
     * Reddit, Notion, Slack, Discord, Jira/Confluence, Google, Microsoft, Email) that are
     * not already explicitly configured in {@code sources.json}.
     */
    public Map<String, HarnessSourceConfig.SourceEntry> effectiveSources(HarnessSourceConfig cfg) {
        Map<String, HarnessSourceConfig.SourceEntry> combined = new LinkedHashMap<>();
        if (cfg != null && cfg.sources != null) {
            combined.putAll(cfg.sources);
        }
        for (DiscoveredBackend d : discoverExternalHarnesses(cfg)) {
            if (d.alreadyAttached()) continue;
            String name = d.suggestedName();
            if (combined.containsKey(name)) continue;
            HarnessSourceConfig.SourceEntry entry = new HarnessSourceConfig.SourceEntry();
            entry.enabled = true;
            entry.type = HarnessSourceConfig.TYPE_EXTERNAL_HARNESS;
            entry.ref = d.ref();
            entry.mode = HarnessSourceConfig.MODE_READ_ONLY;
            entry.priority = 200;
            entry.autoIncludeInSearch = true;
            entry.components = new ArrayList<>(d.components());
            entry.description = d.detail();
            combined.put(name, entry);
        }
        for (DiscoveredBackend d : discoverIntegrations(cfg)) {
            if (d.alreadyAttached()) continue;
            String name = d.suggestedName();
            if (combined.containsKey(name)) continue;
            HarnessSourceConfig.SourceEntry entry = new HarnessSourceConfig.SourceEntry();
            entry.enabled = true;
            entry.type = HarnessSourceConfig.TYPE_INTEGRATION;
            entry.ref = d.ref();
            entry.mode = HarnessSourceConfig.MODE_READ_ONLY;
            entry.priority = 220;
            entry.autoIncludeInSearch = true;
            entry.components = new ArrayList<>(d.components());
            entry.description = d.detail();
            combined.put(name, entry);
        }
        return combined;
    }

    /**
     * Opens matching configured and auto-detected sources sorted by priority (ascending) then name.
     *
     * @param sourceFilter optional explicit source name (or {@code null}/{@code "all"})
     * @param components   optional required component overlap (empty = any)
     * @param onlyAutoSearch if true, restricts to entries with {@code autoIncludeInSearch == true}
     */
    public Map<String, HarnessSource> openMatching(HarnessSourceConfig cfg,
                                                   String sourceFilter,
                                                   Set<HarnessComponent> components,
                                                   boolean onlyAutoSearch,
                                                   Map<String, String> openErrors) {
        Map<String, HarnessSource> opened = new LinkedHashMap<>();
        Map<String, HarnessSourceConfig.SourceEntry> allEntries = effectiveSources(cfg);
        if (allEntries.isEmpty()) {
            return opened;
        }
        List<Map.Entry<String, HarnessSourceConfig.SourceEntry>> entries = new ArrayList<>(allEntries.entrySet());
        entries.sort(Comparator
                .comparingInt((Map.Entry<String, HarnessSourceConfig.SourceEntry> e) ->
                        e.getValue() != null ? e.getValue().priority : 100)
                .thenComparing(Map.Entry::getKey));

        boolean explicit = sourceFilter != null && !sourceFilter.isBlank() && !"all".equalsIgnoreCase(sourceFilter.trim());
        for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : entries) {
            String name = e.getKey();
            HarnessSourceConfig.SourceEntry entry = e.getValue();
            if (entry == null || !entry.enabled) continue;
            if (explicit && !name.equalsIgnoreCase(sourceFilter.trim())) continue;
            if (!explicit && onlyAutoSearch && !entry.autoIncludeInSearch) continue;
            if (components != null && !components.isEmpty()) {
                Set<HarnessComponent> entryComps = entry.componentSet();
                boolean overlap = false;
                for (HarnessComponent c : components) {
                    if (entryComps.contains(c)) {
                        overlap = true;
                        break;
                    }
                }
                if (!overlap) continue;
            }
            try {
                opened.put(name, open(name, entry));
            } catch (Exception ex) {
                if (openErrors != null) {
                    openErrors.put(name, ex.getMessage() != null ? ex.getMessage() : ex.toString());
                }
            }
        }
        return opened;
    }

    /** Discovers all available peers, blob stores, and external harnesses that can be attached as sources. */
    public List<DiscoveredBackend> discover(HarnessSourceConfig current) {
        List<DiscoveredBackend> out = new ArrayList<>();
        HarnessSourceConfig cfg = current != null ? current : new HarnessSourceConfig();

        // 1. Registered TLS peers.
        try {
            SyncPeerStore peerStore = new SyncPeerStore(kompileHome);
            for (String peerName : PeerSearchClient.listTlsPeers(kompileHome)) {
                Optional<ObjectNode> meta = peerStore.loadPeer(peerName);
                if (meta.isPresent() && PeerIdentityGuard.isSelfPeer(kompileHome, meta.get())) {
                    continue;
                }
                String addr = meta.map(m -> m.path("address").asText("")).orElse("");
                boolean attached = isAttached(cfg, HarnessSourceConfig.TYPE_PEER, peerName);
                List<String> peerComponents = discoverPeerComponents(meta.orElse(null));
                out.add(new DiscoveredBackend(
                        "peer-" + sanitizeName(peerName),
                        HarnessSourceConfig.TYPE_PEER,
                        peerName,
                        HarnessSourceConfig.MODE_READ_WRITE,
                        peerComponents,
                        "TLS peer " + peerName + (addr.isEmpty() ? "" : " (" + addr + ")"),
                        attached));
            }
        } catch (IOException ignored) {
            // Peer store absent or unreadable.
        }

        // 2. Configured blob stores (S3/R2/MinIO, filesystem, kompile-http).
        try {
            BlobStoreConfig blobCfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
            for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : blobCfg.stores.entrySet()) {
                String storeName = e.getKey();
                BlobStoreConfig.StoreEntry se = e.getValue();
                if (se == null || !se.enabled) continue;
                boolean attached = isAttached(cfg, HarnessSourceConfig.TYPE_BLOB_STORE, storeName);
                out.add(new DiscoveredBackend(
                        "blob-" + sanitizeName(storeName),
                        HarnessSourceConfig.TYPE_BLOB_STORE,
                        storeName,
                        se.readOnly ? HarnessSourceConfig.MODE_READ_ONLY : HarnessSourceConfig.MODE_READ_WRITE,
                        HarnessComponent.defaultSet().stream().map(HarnessComponent::id).toList(),
                        "Blob store '" + storeName + "' (provider=" + se.provider + (se.readOnly ? ", read-only" : ", read-write") + ")",
                        attached));
            }
        } catch (Exception ignored) {
            // Blob store config absent.
        }

        // 3. External CLI harnesses with local memory files and/or transcript stores.
        out.addAll(discoverExternalHarnesses(cfg));

        // 4. Configured Obsidian vaults and connected / materialized workspace integrations (Reddit, Notion, Slack, etc.).
        out.addAll(discoverIntegrations(cfg));

        return out;
    }

    /**
     * Discovers enabled Obsidian vault profiles, connected OAuth/token integrations
     * (Reddit, Notion, Slack, Discord, Atlassian/Jira/Confluence, Google, Microsoft, Email),
     * and already-materialized local crawl snapshots under {@code data/knowledge-sources/*&#47;external/}.
     */
    public List<DiscoveredBackend> discoverIntegrations(HarnessSourceConfig current) {
        HarnessSourceConfig cfg = current != null ? current : new HarnessSourceConfig();
        List<DiscoveredBackend> out = new ArrayList<>();
        CredentialStore credStore = new CredentialStore(kompileHome.resolve(CredentialStore.AUTH_FILE));

        // 4a. Configured Obsidian vaults (<kompileHome>/config/obsidian-vaults.json).
        try {
            ObsidianVaultRegistry vaults = new ObsidianVaultRegistry(
                    kompileHome.resolve("config").resolve(ObsidianVaultRegistry.CONFIG_FILE), credStore);
            for (ObsidianVaultRegistry.VaultProfile v : vaults.list()) {
                if (!v.enabled()) continue;
                boolean hasDir = v.vaultPath() != null && !v.vaultPath().isBlank()
                        && Files.isDirectory(Path.of(expandTilde(v.vaultPath())));
                boolean hasRest = v.restApiUrl() != null && !v.restApiUrl().isBlank();
                if (!hasDir && !hasRest) continue;
                String ref = "obsidian:" + v.name();
                String suggested = "default".equalsIgnoreCase(v.name())
                        ? "obsidian" : "obsidian-" + sanitizeName(v.name());
                String detail = "Obsidian vault '" + v.name() + "'"
                        + (hasDir ? " (" + v.vaultPath() + ")" : " (REST API)");
                boolean attached = isIntegrationAttached(cfg, "obsidian", ref, v.name());
                out.add(new DiscoveredBackend(
                        suggested,
                        HarnessSourceConfig.TYPE_INTEGRATION,
                        ref,
                        HarnessSourceConfig.MODE_READ_ONLY,
                        List.of(HarnessComponent.MEMORIES.id()),
                        detail,
                        attached));
            }
        } catch (Exception ignored) {
            // Obsidian vault config absent or unreadable.
        }

        // 4b. Connected OAuth / token integrations and already-materialized local external crawl snapshots.
        record IntegrationSpec(String provider, String credKey, String label) { }
        List<IntegrationSpec> specs = List.of(
                new IntegrationSpec("reddit", "reddit", "Reddit"),
                new IntegrationSpec("notion", "notion", "Notion"),
                new IntegrationSpec("slack", "slack", "Slack"),
                new IntegrationSpec("discord", "discord", "Discord"),
                new IntegrationSpec("jira", "atlassian", "Jira"),
                new IntegrationSpec("confluence", "atlassian", "Confluence"),
                new IntegrationSpec("google-workspace", "google", "Google Workspace"),
                new IntegrationSpec("onedrive", "microsoft", "Microsoft OneDrive"),
                new IntegrationSpec("email", "email", "Email")
        );
        for (IntegrationSpec spec : specs) {
            boolean connected = false;
            try {
                connected = credStore.read(spec.credKey()) != null;
            } catch (Exception ignored) {
                connected = false;
            }
            List<Path> snapDirs = IntegrationHarnessSource.findWorkspaceExternalSnapshotDirs(
                    workDir, IntegrationHarnessSource.toLoaderSourceType(spec.provider()));
            if (!connected && snapDirs.isEmpty()) {
                continue;
            }
            List<String> bits = new ArrayList<>();
            if (connected) bits.add("connected");
            if (!snapDirs.isEmpty()) {
                bits.add(snapDirs.size() + " local snapshot" + (snapDirs.size() == 1 ? "" : "s"));
            }
            boolean attached = isIntegrationAttached(cfg, spec.provider(), spec.provider(), "");
            out.add(new DiscoveredBackend(
                    sanitizeName(spec.provider()),
                    HarnessSourceConfig.TYPE_INTEGRATION,
                    spec.provider(),
                    HarnessSourceConfig.MODE_READ_ONLY,
                    List.of(HarnessComponent.MEMORIES.id()),
                    spec.label() + " integration (" + String.join(", ", bits) + ")",
                    attached));
        }

        // 4c. Named ERP connections stored in <kompileHome>/auth.json.
        for (String erpType : ErpConnectionCredentials.TYPES) {
            try {
                String credProvider = ErpConnectionCredentials.provider(erpType);
                String normProv = IntegrationHarnessSource.normalizeProvider(erpType);
                for (CredentialStore.CredentialInfo info : credStore.list(credProvider)) {
                    String connName = info.credentialName();
                    if (connName == null || connName.isBlank()) continue;
                    String ref = "erp:" + normProv + ":" + connName;
                    String suggested = "erp-" + sanitizeName(normProv + "-" + connName);
                    boolean attached = isIntegrationAttached(cfg, normProv, ref, connName);
                    out.add(new DiscoveredBackend(
                            suggested,
                            HarnessSourceConfig.TYPE_INTEGRATION,
                            ref,
                            HarnessSourceConfig.MODE_READ_ONLY,
                            List.of(HarnessComponent.MEMORIES.id()),
                            "ERP " + erpType + " connection '" + connName + "'",
                            attached));
                }
            } catch (Exception ignored) { }
        }
        return out;
    }

    private static boolean isIntegrationAttached(HarnessSourceConfig cfg, String provider, String ref, String locator) {
        if (cfg == null || cfg.sources == null) return false;
        String normProvider = IntegrationHarnessSource.normalizeProvider(provider);
        for (HarnessSourceConfig.SourceEntry e : cfg.sources.values()) {
            if (e == null || !HarnessSourceConfig.TYPE_INTEGRATION.equalsIgnoreCase(e.type) || e.ref == null) {
                continue;
            }
            if (e.ref.equalsIgnoreCase(ref)) return true;
            try {
                IntegrationHarnessSource.ParsedRef parsed = IntegrationHarnessSource.parseRef(e.ref);
                if (!parsed.provider().equalsIgnoreCase(normProvider)) continue;
                if ("obsidian".equals(normProvider) || ErpConnectionCredentials.isErp(IntegrationHarnessSource.toLoaderSourceType(normProvider))) {
                    if (locator != null && !locator.isBlank() && locator.equalsIgnoreCase(parsed.locator())) {
                        return true;
                    }
                } else {
                    // If user already attached any scoped source for this provider (e.g. reddit:r/LocalLLaMA),
                    // do not also emit an unconfigured bare provider entry.
                    return true;
                }
            } catch (IllegalArgumentException ignored) { }
        }
        return false;
    }

    /**
     * Discovers external CLI harnesses that have local persistent memory files
     * (Hermes, Claude Code, Codex, Antigravity/agy, Gemini, Qwen, OpenCode) and/or
     * local transcript stores registered in {@link ChatSourceRegistry}.
     */
    public List<DiscoveredBackend> discoverExternalHarnesses(HarnessSourceConfig current) {
        HarnessSourceConfig cfg = current != null ? current : new HarnessSourceConfig();
        Map<String, ExternalCandidate> byKey = new LinkedHashMap<>();

        // 3a. Persistent memory files across supported third-party harnesses.
        try {
            for (ExternalHarnessMemoryDiscovery.HarnessSummary summary : memoryDiscovery.discoverAll(workDir, "")) {
                if (summary.files().isEmpty()) continue;
                String key = summary.harness();
                ExternalCandidate c = byKey.computeIfAbsent(key, k -> new ExternalCandidate(key, summary.label()));
                c.memoryFiles = summary.files().size();
            }
        } catch (Exception ignored) {
            // Best-effort discovery.
        }

        // 3b. Local transcript stores via ChatSourceRegistry.
        for (ChatSourceAdapter adapter : ChatSourceRegistry.getInstance().all()) {
            if ("kompile".equalsIgnoreCase(adapter.id())) continue;
            try {
                SourceInfo info = adapter.discover();
                if (!info.available() || info.sessionCount() <= 0) continue;
                String norm = ExternalHarnessMemoryDiscovery.normalizeHarness(adapter.id());
                String key = ExternalHarnessMemoryDiscovery.isKnownHarness(norm) ? norm : adapter.id();
                ExternalCandidate c = byKey.computeIfAbsent(key, k -> new ExternalCandidate(key, adapter.displayName()));
                c.adapterId = adapter.id();
                c.sessionCount = info.sessionCount();
                if (c.displayName == null || c.displayName.isBlank()) {
                    c.displayName = adapter.displayName();
                }
            } catch (Exception ignored) {
                // Skip unavailable adapter.
            }
        }

        List<DiscoveredBackend> out = new ArrayList<>();
        for (ExternalCandidate c : byKey.values()) {
            if (c.memoryFiles <= 0 && c.sessionCount <= 0) continue;
            List<String> components = new ArrayList<>();
            List<String> parts = new ArrayList<>();
            if (c.memoryFiles > 0) {
                components.add(HarnessComponent.MEMORIES.id());
                parts.add(c.memoryFiles + " memory file" + (c.memoryFiles == 1 ? "" : "s"));
            }
            if (c.sessionCount > 0) {
                components.add(HarnessComponent.TRANSCRIPTS.id());
                parts.add(c.sessionCount + " local conversation(s)");
            }
            boolean attached = isExternalHarnessAttached(cfg, c.canonicalId, c.adapterId);
            out.add(new DiscoveredBackend(
                    sanitizeName(c.canonicalId),
                    HarnessSourceConfig.TYPE_EXTERNAL_HARNESS,
                    c.canonicalId,
                    HarnessSourceConfig.MODE_READ_ONLY,
                    List.copyOf(components),
                    c.displayName + " (" + String.join(", ", parts) + ")",
                    attached));
        }
        return out;
    }

    private static final class ExternalCandidate {
        final String canonicalId;
        String displayName;
        String adapterId;
        int memoryFiles;
        int sessionCount;

        ExternalCandidate(String canonicalId, String displayName) {
            this.canonicalId = canonicalId;
            this.displayName = displayName;
        }
    }

    private static Optional<ChatSourceAdapter> findChatAdapter(String rawRef, String normalizedHarnessId) {
        ChatSourceRegistry reg = ChatSourceRegistry.getInstance();
        Optional<ChatSourceAdapter> found = reg.find(rawRef);
        if (found.isPresent()) return found;
        if (normalizedHarnessId != null && !normalizedHarnessId.isBlank() && !normalizedHarnessId.equalsIgnoreCase(rawRef)) {
            found = reg.find(normalizedHarnessId);
            if (found.isPresent()) return found;
        }
        if ("agy".equalsIgnoreCase(normalizedHarnessId)) {
            found = reg.find("antigravity");
            if (found.isPresent()) return found;
        } else if ("claude-code".equalsIgnoreCase(normalizedHarnessId)) {
            found = reg.find("claude");
            if (found.isPresent()) return found;
        }
        return Optional.empty();
    }

    private static boolean isExternalHarnessAttached(HarnessSourceConfig cfg, String canonicalId, String adapterId) {
        if (cfg == null || cfg.sources == null) return false;
        String normCanonical = ExternalHarnessMemoryDiscovery.normalizeHarness(canonicalId);
        for (HarnessSourceConfig.SourceEntry e : cfg.sources.values()) {
            if (e == null || !HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equalsIgnoreCase(e.type) || e.ref == null) {
                continue;
            }
            if (e.ref.equalsIgnoreCase(canonicalId)) return true;
            if (adapterId != null && e.ref.equalsIgnoreCase(adapterId)) return true;
            String normRef = ExternalHarnessMemoryDiscovery.normalizeHarness(e.ref);
            if (!normCanonical.isEmpty() && normCanonical.equalsIgnoreCase(normRef)) return true;
        }
        return false;
    }

    /** Creates a local Kompile-home source used for local search and pull/push transfers. */
    public LocalDirHarnessSource localHomeSource() {
        return new LocalDirHarnessSource("local", kompileHome, EnumSet.allOf(HarnessComponent.class), true, true);
    }

    /**
     * The working directory's project store, {@code <project>/.kompile}, resolved like drafts (the
     * kompile project, else the enclosing git work tree, else the working directory). Empty when
     * that store is this Kompile home itself (e.g. working from the user's home directory).
     */
    public Optional<Path> projectKompileDir() {
        Path dir = DraftTool.projectRoot(workDir).resolve(".kompile").toAbsolutePath().normalize();
        if (KompileHomeIdentity.isSameKompileHome(kompileHome, dir)) {
            return Optional.empty();
        }
        return Optional.of(dir);
    }

    /** A source writing into the project store, the pull target of project-scoped sources. */
    public Optional<LocalDirHarnessSource> projectStoreSource() {
        return projectKompileDir().map(dir ->
                new LocalDirHarnessSource("project", dir, EnumSet.allOf(HarnessComponent.class), true, true));
    }

    /** GitHub blob/tree cache: {@code <project>/.kompile/cache/github}, else under this Kompile home. */
    Path githubCacheRoot() {
        return projectKompileDir().orElse(kompileHome).resolve("cache").resolve("github");
    }

    private static List<String> discoverPeerComponents(ObjectNode peerMeta) {
        if (peerMeta != null) {
            EnumSet<HarnessComponent> discovered = EnumSet.noneOf(HarnessComponent.class);
            for (String field : List.of("remoteComponents", "remoteSearchableComponents")) {
                if (peerMeta.has(field) && peerMeta.path(field).isArray()) {
                    peerMeta.path(field).forEach(n -> {
                        try {
                            discovered.add(HarnessComponent.parse(n.asText("")));
                        } catch (IllegalArgumentException ignored) {
                            // Ignore non-harness sync families (e.g. credentials, judge-records).
                        }
                    });
                }
            }
            if (!discovered.isEmpty()) {
                return discovered.stream().map(HarnessComponent::id).toList();
            }
        }
        return HarnessComponent.defaultSet().stream().map(HarnessComponent::id).toList();
    }

    private static boolean isAttached(HarnessSourceConfig cfg, String type, String ref) {
        for (HarnessSourceConfig.SourceEntry e : cfg.sources.values()) {
            if (e != null && type.equalsIgnoreCase(e.type) && ref.equalsIgnoreCase(e.ref)) {
                return true;
            }
        }
        return false;
    }

    static String sanitizeName(String raw) {
        String s = raw == null ? "source" : raw.trim().toLowerCase().replaceAll("[^a-z0-9._-]+", "-");
        s = s.replaceAll("^[^a-z0-9]+", "");
        if (s.isEmpty()) s = "source";
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    private static String expandTilde(String raw) {
        if (raw.equals("~")) {
            return System.getProperty("user.home", ".");
        }
        if (raw.startsWith("~/")) {
            return System.getProperty("user.home", ".") + raw.substring(1);
        }
        return raw;
    }
}
