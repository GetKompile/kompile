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
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import ai.kompile.cli.main.sync.PeerIdentityGuard;
import ai.kompile.cli.main.sync.PeerSearchClient;
import ai.kompile.cli.main.sync.SyncPeerStore;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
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

    public HarnessSourceRegistry(Path kompileHome, Path workDir) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workDir = workDir != null ? workDir.toAbsolutePath().normalize() : null;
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
                ChatSourceAdapter adapter = ChatSourceRegistry.getInstance().find(entry.ref.trim())
                        .orElseThrow(() -> new IllegalArgumentException("Unknown external harness adapter: " + entry.ref.trim()));
                yield new ExternalHarnessChatSource(name, adapter);
            }
            case HarnessSourceConfig.TYPE_GITHUB_RELEASES -> {
                if (entry.ref == null || entry.ref.isBlank()) {
                    throw new IllegalArgumentException("GitHub releases source '" + name + "' requires ref=<owner>/<repo>");
                }
                yield new GitHubReleasesHarnessSource(name, entry.ref.trim(), readable);
            }
            default -> throw new IllegalArgumentException("Unsupported source type: " + type);
        };
    }

    /**
     * Opens matching configured sources sorted by priority (ascending) then name.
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
        if (cfg == null || cfg.sources == null || cfg.sources.isEmpty()) {
            return opened;
        }
        List<Map.Entry<String, HarnessSourceConfig.SourceEntry>> entries = new ArrayList<>(cfg.sources.entrySet());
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

        // 3. External CLI harnesses with local transcript stores.
        for (ChatSourceAdapter adapter : ChatSourceRegistry.getInstance().all()) {
            if ("kompile".equalsIgnoreCase(adapter.id())) continue;
            try {
                SourceInfo info = adapter.discover();
                if (!info.available() || info.sessionCount() <= 0) continue;
                boolean attached = isAttached(cfg, HarnessSourceConfig.TYPE_EXTERNAL_HARNESS, adapter.id());
                out.add(new DiscoveredBackend(
                        sanitizeName(adapter.id()),
                        HarnessSourceConfig.TYPE_EXTERNAL_HARNESS,
                        adapter.id(),
                        HarnessSourceConfig.MODE_READ_ONLY,
                        List.of(HarnessComponent.TRANSCRIPTS.id()),
                        adapter.displayName() + " (" + info.sessionCount() + " local conversation(s))",
                        attached));
            } catch (Exception ignored) {
                // Skip unavailable adapter.
            }
        }

        return out;
    }

    /** Creates a local Kompile-home source used for local search and pull/push transfers. */
    public LocalDirHarnessSource localHomeSource() {
        return new LocalDirHarnessSource("local", kompileHome, EnumSet.allOf(HarnessComponent.class), true, true);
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
