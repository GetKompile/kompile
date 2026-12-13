/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * One-way component migration engine between Kompile peers (local home, pinned-TLS peers,
 * SSH peers, or peer-to-peer relayed through this CLI).
 *
 * <p>Reuses {@link SyncCatalog}, {@link SyncPaths}, {@link SyncInventoryScanner},
 * {@link PeerConnection}, and {@link SyncSession} so all path-allowlist, SHA-256 verification,
 * self-peer protection, and TLS pinning guarantees apply identically to migration.</p>
 */
public final class PeerMigrationService {

    public static final String LOCAL_TARGET = "local";

    /** Default migration selection: memories, transcripts, skills, and roles. */
    public static final List<String> DEFAULT_COMPONENTS = List.of(
            SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS, SyncCatalog.SKILLS, SyncCatalog.ROLES);

    /** All portable non-secret components plus transcripts. */
    public static final List<String> PORTABLE_WITH_TRANSCRIPTS = List.of(
            SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS, SyncCatalog.SKILLS, SyncCatalog.ROLES,
            SyncCatalog.PROMPTS, SyncCatalog.PROVIDER_SKILLS, SyncCatalog.AGENTS,
            SyncCatalog.CONFIG, SyncCatalog.EXTENSIONS);

    /** Display order for interactive component checklists (memories and transcripts first). */
    public static final List<String> ORDERED_COMPONENTS = List.of(
            SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS, SyncCatalog.SKILLS, SyncCatalog.ROLES,
            SyncCatalog.PROMPTS, SyncCatalog.PROVIDER_SKILLS, SyncCatalog.AGENTS,
            SyncCatalog.CONFIG, SyncCatalog.EXTENSIONS, SyncCatalog.CLI_SETTINGS,
            SyncCatalog.CREDENTIALS, SyncCatalog.JUDGE_RECORDS,
            SyncCatalog.HARNESS_SETTINGS, SyncCatalog.HARNESS_CREDENTIALS);

    public enum ConflictPolicy {
        SKIP,
        OVERWRITE,
        ABORT;

        public static ConflictPolicy parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return SKIP;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "skip", "keep", "keep-target", "preserve" -> SKIP;
                case "overwrite", "replace", "force" -> OVERWRITE;
                case "abort", "fail", "strict" -> ABORT;
                default -> throw new IllegalArgumentException(
                        "Invalid --on-conflict policy: " + raw + " (use skip | overwrite | abort)");
            };
        }
    }

    public enum Action {
        COPY,
        OVERWRITE,
        SKIP_CONFLICT,
        CONFLICT,
        UNCHANGED
    }

    public record PeerSummary(String id, String transport, String detail, boolean local, boolean valid, String invalidReason) { }

    public record EndpointSpec(String raw, String kind, String name, Path localHome,
                               ObjectNode peerRecord, int sshPort, Path remoteHomeOverride) {
        public boolean isLocal() {
            return "local".equals(kind);
        }

        public boolean isTls() {
            return "tls".equals(kind);
        }

        public boolean isSsh() {
            return "ssh".equals(kind);
        }

        public String label() {
            if (isLocal()) {
                return localHome != null ? "local (" + localHome + ")" : "local";
            }
            if (isTls()) {
                String addr = peerRecord != null ? peerRecord.path("address").asText("") : "";
                return addr.isBlank() ? name + " (tls)" : name + " (tls · " + addr + ")";
            }
            String ssh = peerRecord != null ? peerRecord.path("ssh").asText(name) : name;
            return name.equals(ssh) ? ssh + " (ssh)" : name + " (ssh · " + ssh + ")";
        }
    }

    public record MigrationRequest(
            String fromTarget,
            String toTarget,
            List<String> components,
            SyncScope scope,
            ConflictPolicy conflictPolicy,
            boolean move,
            boolean dryRun,
            Path fromHomeOverride,
            Path toHomeOverride,
            int fromSshPort,
            int toSshPort,
            Path userHomeOverride) {
    }

    public record PlanItem(SyncEntry entry, Action action, String sourceHash, String destinationHash, String note) {
        public String describe() {
            String base = switch (action) {
                case COPY -> "[COPY]      " + entry.packagePath() + " (" + entry.size() + " B)";
                case OVERWRITE -> "[OVERWRITE] " + entry.packagePath() + " (" + entry.size() + " B)";
                case SKIP_CONFLICT -> "[SKIP]      " + entry.packagePath();
                case CONFLICT -> "[CONFLICT]  " + entry.packagePath();
                case UNCHANGED -> "[UNCHANGED] " + entry.packagePath();
            };
            return (note != null && !note.isBlank()) ? base + " — " + note : base;
        }
    }

    public record ComponentStats(int copy, int overwrite, int skipped, int conflicts, int unchanged) { }

    public record MigrationResult(
            String sourceLabel,
            String destinationLabel,
            SyncScope scope,
            List<String> components,
            ConflictPolicy conflictPolicy,
            boolean move,
            boolean dryRun,
            boolean applied,
            boolean abortedForConflicts,
            List<PlanItem> items,
            List<String> notes,
            int copiedCount,
            int overwrittenCount,
            int skippedCount,
            int conflictCount,
            int unchangedCount,
            int deletedFromSourceCount,
            long bytesTransferred) {

        public boolean hasChangesToApply() {
            return copiedCount + overwrittenCount > 0 || (move && unchangedCount > 0);
        }

        public Map<String, ComponentStats> byComponent() {
            Map<String, int[]> counts = new LinkedHashMap<>();
            for (String c : components) {
                counts.put(c, new int[5]);
            }
            for (PlanItem item : items) {
                int[] c = counts.computeIfAbsent(item.entry().component(), k -> new int[5]);
                switch (item.action()) {
                    case COPY -> c[0]++;
                    case OVERWRITE -> c[1]++;
                    case SKIP_CONFLICT -> c[2]++;
                    case CONFLICT -> c[3]++;
                    case UNCHANGED -> c[4]++;
                }
            }
            Map<String, ComponentStats> out = new LinkedHashMap<>();
            counts.forEach((k, v) -> out.put(k, new ComponentStats(v[0], v[1], v[2], v[3], v[4])));
            return out;
        }

        public ObjectNode toJson() {
            ObjectNode root = SyncProtocol.mapper().createObjectNode();
            root.put("ok", !abortedForConflicts);
            root.put("source", sourceLabel);
            root.put("destination", destinationLabel);
            root.put("scope", scope.label());
            root.put("conflictPolicy", conflictPolicy.name().toLowerCase(Locale.ROOT));
            root.put("move", move);
            root.put("dryRun", dryRun);
            root.put("applied", applied);
            root.put("abortedForConflicts", abortedForConflicts);
            ArrayNode comps = root.putArray("components");
            components.forEach(comps::add);
            ObjectNode summary = root.putObject("summary");
            summary.put("copy", copiedCount);
            summary.put("overwrite", overwrittenCount);
            summary.put("skipped", skippedCount);
            summary.put("conflicts", conflictCount);
            summary.put("unchanged", unchangedCount);
            summary.put("deletedFromSource", deletedFromSourceCount);
            summary.put("bytesTransferred", bytesTransferred);
            ObjectNode perComp = root.putObject("byComponent");
            byComponent().forEach((name, stats) -> {
                ObjectNode c = perComp.putObject(name);
                c.put("copy", stats.copy());
                c.put("overwrite", stats.overwrite());
                c.put("skipped", stats.skipped());
                c.put("conflicts", stats.conflicts());
                c.put("unchanged", stats.unchanged());
            });
            ArrayNode itemArr = root.putArray("items");
            for (PlanItem item : items) {
                ObjectNode n = itemArr.addObject();
                n.put("component", item.entry().component());
                n.put("path", item.entry().relativePath());
                n.put("packagePath", item.entry().packagePath());
                n.put("action", item.action().name());
                n.put("size", item.entry().size());
                if (item.note() != null && !item.note().isBlank()) {
                    n.put("note", item.note());
                }
            }
            if (!notes.isEmpty()) {
                ArrayNode noteArr = root.putArray("notes");
                notes.forEach(noteArr::add);
            }
            return root;
        }
    }

    private final Path home;
    private final Path workDir;
    private final SyncPeerStore peerStore;

    public PeerMigrationService(Path home, Path workDir) {
        this.home = KompileHomeIdentity.canonicalize(home != null ? home : KompileHome.homeDirectory().toPath());
        this.workDir = (workDir != null ? workDir : Path.of(System.getProperty("user.dir")))
                .toAbsolutePath().normalize();
        this.peerStore = new SyncPeerStore(this.home);
    }

    public Path home() {
        return home;
    }

    public Path workDir() {
        return workDir;
    }

    /** Validates and expands component names and migrate presets. */
    public static List<String> resolveComponents(List<String> requested, List<String> excluded) {
        Set<String> expanded = new LinkedHashSet<>();
        if (requested == null || requested.isEmpty()) {
            expanded.addAll(DEFAULT_COMPONENTS);
        } else {
            expandTokens(requested, expanded);
        }
        if (excluded != null && !excluded.isEmpty()) {
            Set<String> drop = new LinkedHashSet<>();
            expandTokens(excluded, drop);
            expanded.removeAll(drop);
            if (expanded.isEmpty()) {
                throw new IllegalArgumentException("No migration components remain after applying --exclude.");
            }
        }
        return List.copyOf(expanded);
    }

    private static void expandTokens(List<String> rawList, Set<String> out) {
        for (String raw : rawList) {
            if (raw == null) continue;
            for (String part : raw.split("[,\\s]+")) {
                String token = part.trim().toLowerCase(Locale.ROOT);
                if (token.isEmpty()) continue;
                switch (token) {
                    case "migrate", "migrate-default" -> out.addAll(DEFAULT_COMPONENTS);
                    case "portable-all", "portable+transcripts" -> out.addAll(PORTABLE_WITH_TRANSCRIPTS);
                    default -> out.addAll(SyncCatalog.validate(List.of(token)));
                }
            }
        }
    }

    /** Lists the local endpoint plus all registered TLS and SSH peers. */
    public List<PeerSummary> listAvailablePeers() {
        List<PeerSummary> list = new ArrayList<>();
        list.add(new PeerSummary(LOCAL_TARGET, "local", home.toString(), true, true, null));

        Map<String, ObjectNode> allPeers = new LinkedHashMap<>();
        try {
            for (String name : peerStore.listPeers()) {
                try {
                    peerStore.loadPeer(name).ifPresent(p -> allPeers.put(name, p));
                } catch (IOException e) {
                    list.add(new PeerSummary(name, "peer", "", false, false, "unreadable peer config: " + e.getMessage()));
                }
            }
        } catch (IOException ignored) {
            // Missing/unreadable peers directory simply means no registered peers yet.
        }
        for (Map.Entry<String, ObjectNode> entry : allPeers.entrySet()) {
            String name = entry.getKey();
            ObjectNode peer = entry.getValue();
            String address = peer.path("address").asText("");
            String ssh = peer.path("ssh").asText("");
            String transport = !address.isBlank() ? "tls" : (!ssh.isBlank() ? "ssh" : "peer");
            String detail = !address.isBlank() ? address : ssh;
            PeerIdentityGuard.Validation validation = PeerIdentityGuard.evaluateStoredPeer(home, name, peer, allPeers);
            list.add(new PeerSummary(name, transport, detail, false, validation.valid(), validation.reason()));
        }
        return list;
    }

    /** Resolves an endpoint token ({@code local}, {@code local:/path}, peer name, or {@code user@host}). */
    public EndpointSpec resolveEndpoint(String rawTarget, Path homeOverride, int sshPortOverride) throws IOException {
        if (rawTarget == null || rawTarget.isBlank()) {
            throw new IllegalArgumentException("Migration endpoint must not be blank (use 'local', a peer name, 'local:/path', or 'user@host').");
        }
        String token = rawTarget.trim();
        if (LOCAL_TARGET.equalsIgnoreCase(token)) {
            Path resolvedHome = homeOverride != null
                    ? SyncPaths.expandHome(homeOverride).toAbsolutePath().normalize()
                    : home;
            return new EndpointSpec(token, "local", LOCAL_TARGET, resolvedHome, null, -1, null);
        }
        if (token.toLowerCase(Locale.ROOT).startsWith("local:")) {
            String pathPart = token.substring("local:".length()).trim();
            if (pathPart.isEmpty()) {
                throw new IllegalArgumentException("Expected a directory path after 'local:'.");
            }
            Path resolvedHome = SyncPaths.expandHome(Path.of(pathPart)).toAbsolutePath().normalize();
            return new EndpointSpec(token, "local", "local:" + resolvedHome, resolvedHome, null, -1, null);
        }

        Optional<ObjectNode> stored = SyncPeerStore.isValidPeerName(token)
                ? peerStore.loadPeer(token)
                : Optional.empty();
        if (stored.isPresent()) {
            ObjectNode peer = stored.get();
            if (peer.hasNonNull("address") && !peer.path("address").asText("").isBlank()) {
                return new EndpointSpec(token, "tls", token, null, peer, -1, homeOverride);
            }
            if (peer.hasNonNull("ssh") && !peer.path("ssh").asText("").isBlank()) {
                int port = sshPortOverride > 0 ? sshPortOverride : peer.path("port").asInt(-1);
                return new EndpointSpec(token, "ssh", token, null, peer, port, homeOverride);
            }
            throw new IllegalArgumentException("Registered peer '" + token + "' has neither a TLS address nor an SSH target.");
        }

        if (token.contains("@") && SyncTransport.isValidSshTarget(token)) {
            ObjectNode adHoc = SyncProtocol.mapper().createObjectNode();
            adHoc.put("name", token);
            adHoc.put("ssh", token);
            if (sshPortOverride > 0) adHoc.put("port", sshPortOverride);
            if (homeOverride != null) adHoc.put("remoteHome", homeOverride.toString());
            return new EndpointSpec(token, "ssh", token, null, adHoc, sshPortOverride, homeOverride);
        }

        throw new IllegalArgumentException("Unknown peer '" + token + "'. Use 'local', 'local:/path', an SSH target (user@host), or a registered peer name (run 'kompile migrate --list-peers').");
    }

    /** Plans and optionally executes a migration according to {@code request}. */
    public MigrationResult migrate(MigrationRequest request, Consumer<String> progressLog) throws IOException {
        Objects.requireNonNull(request, "request");
        Consumer<String> log = progressLog != null ? progressLog : s -> { };
        List<String> components = request.components() == null || request.components().isEmpty()
                ? DEFAULT_COMPONENTS
                : List.copyOf(request.components());
        SyncScope scope = request.scope() != null ? request.scope() : SyncScope.global();
        ConflictPolicy policy = request.conflictPolicy() != null ? request.conflictPolicy() : ConflictPolicy.SKIP;

        EndpointSpec sourceSpec = resolveEndpoint(request.fromTarget(), request.fromHomeOverride(), request.fromSshPort());
        EndpointSpec destSpec = resolveEndpoint(request.toTarget(), request.toHomeOverride(), request.toSshPort());

        validateEndpointsAndScope(sourceSpec, destSpec, scope, components);

        try (EndpointAdapter source = openAdapter(sourceSpec, scope, components, request.userHomeOverride(), log);
             EndpointAdapter dest = openAdapter(destSpec, scope, components, request.userHomeOverride(), log)) {

            source.connect();
            dest.connect();
            validateLiveIdentities(sourceSpec, source, destSpec, dest);

            Map<String, List<SyncEntry>> sourceInv = source.inventory(scope, components);
            Map<String, List<SyncEntry>> destInv = dest.inventory(scope, components);

            // Validate every remote-supplied path against SyncPaths allowlists before planning/IO.
            validateInventoryPaths(sourceInv);
            validateInventoryPaths(destInv);

            List<PlanItem> planItems = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            int copyCount = 0;
            int overwriteCount = 0;
            int skipCount = 0;
            int conflictCount = 0;
            int unchangedCount = 0;

            boolean hasNonIndexMemoryWork = hasNonIndexMemoryEntries(sourceInv);

            for (String component : components) {
                Map<String, SyncEntry> srcByPath = indexByPath(sourceInv.get(component));
                Map<String, SyncEntry> dstByPath = indexByPath(destInv.get(component));
                Set<String> srcPaths = new TreeSet<>(srcByPath.keySet());

                for (String relPath : srcPaths) {
                    SyncEntry srcEntry = srcByPath.get(relPath);
                    SyncEntry dstEntry = dstByPath.get(relPath);

                    if (dstEntry == null) {
                        if (isMemoryIndex(component, relPath) && hasNonIndexMemoryWork && !dstByPath.isEmpty()) {
                            planItems.add(new PlanItem(srcEntry, Action.SKIP_CONFLICT, srcEntry.sha256(), null,
                                    "derived memory index; destination MEMORY.md will be reconciled after migration"));
                            skipCount++;
                            continue;
                        }
                        planItems.add(new PlanItem(srcEntry, Action.COPY, srcEntry.sha256(), null, null));
                        copyCount++;
                    } else if (Objects.equals(srcEntry.sha256(), dstEntry.sha256())) {
                        planItems.add(new PlanItem(srcEntry, Action.UNCHANGED, srcEntry.sha256(), dstEntry.sha256(), null));
                        unchangedCount++;
                    } else if (isMemoryIndex(component, relPath)) {
                        // MEMORY.md is auto-derived; never fail or clobber destination index blindly.
                        planItems.add(new PlanItem(srcEntry, Action.SKIP_CONFLICT, srcEntry.sha256(), dstEntry.sha256(),
                                "derived memory index; destination MEMORY.md will be reconciled after migration"));
                        skipCount++;
                        notes.add("memories/MEMORY.md differs on destination and will be reconciled from migrated memory files.");
                    } else {
                        switch (policy) {
                            case SKIP -> {
                                planItems.add(new PlanItem(srcEntry, Action.SKIP_CONFLICT, srcEntry.sha256(), dstEntry.sha256(),
                                        "exists on destination with different content (policy=skip)"));
                                skipCount++;
                            }
                            case OVERWRITE -> {
                                planItems.add(new PlanItem(srcEntry, Action.OVERWRITE, srcEntry.sha256(), dstEntry.sha256(),
                                        "replaces differing destination file"));
                                overwriteCount++;
                            }
                            case ABORT -> {
                                planItems.add(new PlanItem(srcEntry, Action.CONFLICT, srcEntry.sha256(), dstEntry.sha256(),
                                        "differs on destination (policy=abort)"));
                                conflictCount++;
                            }
                        }
                    }
                }
            }

            if (conflictCount > 0) {
                return new MigrationResult(
                        sourceSpec.label(), destSpec.label(), scope, components, policy,
                        request.move(), request.dryRun(), false, true,
                        List.copyOf(planItems), List.copyOf(notes),
                        copyCount, overwriteCount, skipCount, conflictCount, unchangedCount, 0, 0L);
            }

            if (request.dryRun()) {
                return new MigrationResult(
                        sourceSpec.label(), destSpec.label(), scope, components, policy,
                        request.move(), true, false, false,
                        List.copyOf(planItems), List.copyOf(notes),
                        copyCount, overwriteCount, skipCount, conflictCount, unchangedCount, 0, 0L);
            }

            long bytesTransferred = 0L;
            boolean touchedDestMemories = false;
            List<SyncEntry> verifiedOnDestination = new ArrayList<>();

            for (PlanItem item : planItems) {
                if (item.action() == Action.COPY || item.action() == Action.OVERWRITE) {
                    byte[] payload = source.read(item.entry());
                    dest.write(item.entry(), payload);
                    bytesTransferred += payload.length;
                    verifiedOnDestination.add(item.entry());
                    if (SyncCatalog.MEMORIES.equals(item.entry().component())) {
                        touchedDestMemories = true;
                    }
                    log.accept((item.action() == Action.OVERWRITE ? "Overwrote " : "Migrated ")
                            + item.entry().packagePath() + " (" + payload.length + " B)");
                } else if (item.action() == Action.UNCHANGED && request.move()) {
                    verifiedOnDestination.add(item.entry());
                }
            }

            if (touchedDestMemories) {
                dest.reconcileMemories();
            }

            int deletedFromSource = 0;
            boolean touchedSourceMemories = false;
            if (request.move() && !verifiedOnDestination.isEmpty()) {
                for (SyncEntry entry : verifiedOnDestination) {
                    if (isMemoryIndex(entry.component(), entry.relativePath())) {
                        continue; // Never delete derived MEMORY.md on source blindly.
                    }
                    source.delete(entry);
                    deletedFromSource++;
                    if (SyncCatalog.MEMORIES.equals(entry.component())) {
                        touchedSourceMemories = true;
                    }
                    log.accept("Removed from source: " + entry.packagePath());
                }
                if (touchedSourceMemories) {
                    source.reconcileMemories();
                }
            }

            return new MigrationResult(
                    sourceSpec.label(), destSpec.label(), scope, components, policy,
                    request.move(), false, true, false,
                    List.copyOf(planItems), List.copyOf(notes),
                    copyCount, overwriteCount, skipCount, conflictCount, unchangedCount,
                    deletedFromSource, bytesTransferred);
        }
    }

    private void validateEndpointsAndScope(EndpointSpec source, EndpointSpec dest,
                                           SyncScope scope, List<String> components) throws IOException {
        if (source.isLocal() && dest.isLocal()) {
            Path srcRoot = scopeRoot(source, scope);
            Path dstRoot = scopeRoot(dest, scope);
            if (KompileHomeIdentity.isSameKompileHome(srcRoot, dstRoot)) {
                throw new IllegalArgumentException("Source and destination resolve to the same Kompile home (" + srcRoot + ").");
            }
        }
        if (!source.isLocal() && !dest.isLocal()) {
            if (source.name().equals(dest.name())) {
                throw new IllegalArgumentException("Source and destination peer cannot be the same ('" + source.name() + "').");
            }
            String srcAddr = source.peerRecord() != null ? source.peerRecord().path("address").asText("") : "";
            String dstAddr = dest.peerRecord() != null ? dest.peerRecord().path("address").asText("") : "";
            if (!srcAddr.isBlank() && srcAddr.equalsIgnoreCase(dstAddr)) {
                throw new IllegalArgumentException("Source and destination peers point to the same TLS address (" + srcAddr + ").");
            }
        }
        if (scope.isProject()) {
            if (source.isTls() || dest.isTls()) {
                throw new IllegalArgumentException("TLS peers expose a fixed global profile; use --scope global (or an SSH/local peer for project scope).");
            }
            if (SyncCatalog.includesSensitive(components)) {
                throw new IllegalArgumentException("Sensitive components (transcripts, credentials, settings, judge-records, harnesses) require --scope global.");
            }
        }
        // Pre-check stored TLS fingerprints/homeIds against local endpoint before connecting.
        if (source.isLocal() && dest.isTls()) {
            Path localRoot = scopeRoot(source, scope);
            PeerIdentityGuard.Validation check = PeerIdentityGuard.evaluateRemotePeer(
                    localRoot, dest.peerRecord().path("fingerprint").asText(""), dest.peerRecord().path("remoteHomeId").asText(""));
            if (!check.valid()) {
                throw new IllegalArgumentException("Refusing to migrate to '" + dest.name() + "': " + check.reason());
            }
        }
        if (dest.isLocal() && source.isTls()) {
            Path localRoot = scopeRoot(dest, scope);
            PeerIdentityGuard.Validation check = PeerIdentityGuard.evaluateRemotePeer(
                    localRoot, source.peerRecord().path("fingerprint").asText(""), source.peerRecord().path("remoteHomeId").asText(""));
            if (!check.valid()) {
                throw new IllegalArgumentException("Refusing to migrate from '" + source.name() + "': " + check.reason());
            }
        }
    }

    private void validateLiveIdentities(EndpointSpec sourceSpec, EndpointAdapter source,
                                        EndpointSpec destSpec, EndpointAdapter dest) throws IOException {
        String srcHomeId = source.homeId();
        String dstHomeId = dest.homeId();
        if (srcHomeId != null && !srcHomeId.isBlank() && srcHomeId.equals(dstHomeId)) {
            throw new IOException("Refusing to migrate: source (" + sourceSpec.label()
                    + ") and destination (" + destSpec.label() + ") share the same Kompile home identity (" + srcHomeId + ").");
        }
    }

    private static void validateInventoryPaths(Map<String, List<SyncEntry>> inventory) throws IOException {
        for (List<SyncEntry> entries : inventory.values()) {
            if (entries == null) continue;
            for (SyncEntry entry : entries) {
                if (!SyncCatalog.isComponent(entry.component())) {
                    throw new IOException("Endpoint returned unknown component: " + entry.component());
                }
                if (!SyncPaths.allowedCliPath(entry.component(), entry.relativePath())) {
                    throw new IOException("Path is not allowlisted for migration: " + entry.packagePath());
                }
            }
        }
    }

    private static boolean hasNonIndexMemoryEntries(Map<String, List<SyncEntry>> inv) {
        List<SyncEntry> memories = inv.get(SyncCatalog.MEMORIES);
        if (memories == null) return false;
        return memories.stream().anyMatch(e -> !isMemoryIndex(e.component(), e.relativePath()));
    }

    private static boolean isMemoryIndex(String component, String relativePath) {
        return SyncCatalog.MEMORIES.equals(component) && "MEMORY.md".equals(relativePath);
    }

    private static Map<String, SyncEntry> indexByPath(List<SyncEntry> entries) {
        Map<String, SyncEntry> map = new TreeMap<>();
        if (entries != null) {
            for (SyncEntry e : entries) {
                map.put(e.relativePath(), e);
            }
        }
        return map;
    }

    private Path scopeRoot(EndpointSpec spec, SyncScope scope) {
        if (scope.isProject()) {
            if (spec.localHome() != null && !spec.localHome().equals(home)) {
                return spec.localHome();
            }
            Path p = Path.of(scope.projectId());
            if (!p.isAbsolute()) {
                p = workDir.resolve(p).toAbsolutePath().normalize();
            }
            return p;
        }
        return spec.localHome() != null ? spec.localHome() : home;
    }

    private EndpointAdapter openAdapter(EndpointSpec spec, SyncScope scope, List<String> components,
                                        Path userHomeOverride, Consumer<String> log) throws IOException {
        if (spec.isLocal()) {
            Path root = scopeRoot(spec, scope);
            SyncPaths paths = SyncPaths.configured(root, scope.kind(), userHomeOverride);
            return new LocalEndpointAdapter(root, paths);
        }
        SyncTransport transport = buildTransport(spec, scope, components);
        return new RemoteEndpointAdapter(spec, transport, log);
    }

    private SyncTransport buildTransport(EndpointSpec spec, SyncScope scope, List<String> components) throws IOException {
        if (spec.isTls()) {
            ObjectNode peer = spec.peerRecord();
            return new PeerConnection(
                    peer.path("address").asText(),
                    peer.path("fingerprint").asText(),
                    PeerTls.readSecret(Path.of(peer.path("tokenFile").asText())));
        }
        ObjectNode peer = spec.peerRecord();
        List<String> options = new ArrayList<>(List.of(
                "--components", String.join(",", components),
                "--scope", scope.kind()));
        String remoteHome = spec.remoteHomeOverride() != null
                ? spec.remoteHomeOverride().toString()
                : peer.path("remoteHome").asText("");
        if (!remoteHome.isBlank()) {
            options.add("--home");
            options.add(remoteHome);
        } else if (scope.isProject()) {
            options.add("--home");
            options.add(scope.projectId());
        }
        String ssh = peer.path("ssh").asText();
        int port = spec.sshPort() > 0 ? spec.sshPort() : peer.path("port").asInt(-1);
        return SyncTransport.ssh(ssh, port, Path.of("ssh"), Map.of(), options, null);
    }

    private interface EndpointAdapter extends AutoCloseable {
        void connect() throws IOException;

        String homeId() throws IOException;

        Map<String, List<SyncEntry>> inventory(SyncScope scope, List<String> components) throws IOException;

        byte[] read(SyncEntry entry) throws IOException;

        void write(SyncEntry entry, byte[] bytes) throws IOException;

        void delete(SyncEntry entry) throws IOException;

        void reconcileMemories();

        @Override
        void close() throws IOException;
    }

    private static final class LocalEndpointAdapter implements EndpointAdapter {
        private final Path scopeRoot;
        private final SyncPaths paths;

        private LocalEndpointAdapter(Path scopeRoot, SyncPaths paths) {
            this.scopeRoot = scopeRoot;
            this.paths = paths;
        }

        @Override
        public void connect() {
            // Direct local filesystem access.
        }

        @Override
        public String homeId() throws IOException {
            if (!Files.exists(scopeRoot)) {
                return "";
            }
            return KompileHomeIdentity.loadOrCreate(scopeRoot).homeId();
        }

        @Override
        public Map<String, List<SyncEntry>> inventory(SyncScope scope, List<String> components) throws IOException {
            return SyncInventoryScanner.scan(paths, components);
        }

        @Override
        public byte[] read(SyncEntry entry) throws IOException {
            return paths.read(entry);
        }

        @Override
        public void write(SyncEntry entry, byte[] bytes) throws IOException {
            paths.write(entry, bytes);
        }

        @Override
        public void delete(SyncEntry entry) throws IOException {
            paths.delete(entry);
        }

        @Override
        public void reconcileMemories() {
            MemoryTool.reconcileIndexBestEffort(paths.componentRoot(SyncCatalog.MEMORIES));
        }

        @Override
        public void close() {
            // Nothing to close.
        }
    }

    private static final class RemoteEndpointAdapter implements EndpointAdapter {
        private final EndpointSpec spec;
        private final SyncSession session;

        private RemoteEndpointAdapter(EndpointSpec spec, SyncTransport transport, Consumer<String> log) {
            this.spec = spec;
            this.session = new SyncSession(transport, Map.of(), Map.of(), entry -> {
                throw new UnsupportedOperationException("Remote adapter does not read local source directly.");
            }, log);
        }

        @Override
        public void connect() throws IOException {
            session.handshake();
        }

        @Override
        public String homeId() {
            return session.remoteHomeId();
        }

        @Override
        public Map<String, List<SyncEntry>> inventory(SyncScope scope, List<String> components) throws IOException {
            try {
                return session.remoteInventory(scope.kind(), components);
            } catch (IOException e) {
                if (e.getMessage() != null && e.getMessage().contains("Component not exposed:")) {
                    throw new IOException("Peer '" + spec.name() + "' rejected requested component (" + e.getMessage()
                            + "). Restart its listener with --expose <component> or exclude it with --exclude.", e);
                }
                throw e;
            }
        }

        @Override
        public byte[] read(SyncEntry entry) throws IOException {
            return session.fetchEntry(entry);
        }

        @Override
        public void write(SyncEntry entry, byte[] bytes) throws IOException {
            session.writeEntry(entry, bytes);
        }

        @Override
        public void delete(SyncEntry entry) throws IOException {
            session.deleteEntry(entry);
        }

        @Override
        public void reconcileMemories() {
            // SyncServeHandler automatically reconciles MEMORY.md after every memories write/delete.
        }

        @Override
        public void close() throws IOException {
            session.close();
        }
    }
}
