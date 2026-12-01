/*
 *   Copyright 2025 Kompile Inc.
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
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unified numbered-menu interactive wizard for bare {@code kompile sync}, {@code kompile sources},
 * and {@code kompile peer}. Follows the CLI's numbered-choice standard at every step — zero
 * free-form typed enum prompts — while delegating all real work to {@link SyncCommand},
 * {@link PeerCommand}, {@link PeerService}, and {@link HarnessSourceService}.
 */
public final class SyncWizard {

    /** Entry focus when launched from a specific bare command. */
    public enum EntryMode { SYNC, SOURCES, PEER }

    @FunctionalInterface
    public interface CommandExecutor {
        int execute(String commandName, String... args);
    }

    private static final List<String> PORTABLE_WITH_TRANSCRIPTS = List.of(
            SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS, SyncCatalog.SKILLS, SyncCatalog.ROLES,
            SyncCatalog.PROMPTS, SyncCatalog.PROVIDER_SKILLS, SyncCatalog.AGENTS,
            SyncCatalog.CONFIG, SyncCatalog.EXTENSIONS);

    private static final List<String> LISTENER_FAMILIES = List.of(
            SyncCatalog.SKILLS, SyncCatalog.MEMORIES, SyncCatalog.ROLES, SyncCatalog.PROMPTS,
            SyncCatalog.PROVIDER_SKILLS, SyncCatalog.AGENTS, SyncCatalog.CONFIG,
            SyncCatalog.EXTENSIONS, SyncCatalog.TRANSCRIPTS, SyncCatalog.JUDGE_RECORDS);

    private static final List<String> SOURCE_FAMILIES = List.of(
            "memories", "transcripts", "skills", "roles", "prompts",
            "provider-skills", "agents", "config", "extensions");

    private final BufferedReader in;
    private final PrintStream out;
    private final Path home;
    private final Path workDir;
    private final CommandExecutor executor;

    public SyncWizard(BufferedReader in, PrintStream out, Path home, Path workDir, CommandExecutor executor) {
        this.in = in;
        this.out = out;
        this.home = home.toAbsolutePath().normalize();
        this.workDir = workDir.toAbsolutePath().normalize();
        this.executor = executor;
    }

    /** Bare {@code kompile sync} entry point. */
    public static int run() {
        return createDefault(null, null).runLoop(EntryMode.SYNC);
    }

    /** Bare {@code kompile sources} interactive entry point. */
    public static int runSources() {
        return createDefault(null, null).runLoop(EntryMode.SOURCES);
    }

    /** Bare {@code kompile sources} interactive entry point with explicit home/workDir. */
    public static int runSources(Path home, Path workDir) {
        return createDefault(home, workDir).runLoop(EntryMode.SOURCES);
    }

    /** Bare {@code kompile peer} interactive entry point. */
    public static int runPeer() {
        return createDefault(null, null).runLoop(EntryMode.PEER);
    }

    /** Bare {@code kompile peer} interactive entry point with explicit home/workDir. */
    public static int runPeer(Path home, Path workDir) {
        return createDefault(home, workDir).runLoop(EntryMode.PEER);
    }

    private static SyncWizard createDefault(Path homeOverride, Path workDirOverride) {
        var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        Path home = homeOverride != null ? homeOverride : KompileHome.homeDirectory().toPath();
        Path workDir = workDirOverride != null ? workDirOverride : Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        return new SyncWizard(reader, System.out, home, workDir, SyncWizard::defaultExecute);
    }

    private static int defaultExecute(String commandName, String... args) {
        return switch (commandName) {
            case "sync" -> new CommandLine(new SyncCommand()).execute(args);
            case "peer" -> new CommandLine(new PeerCommand()).execute(args);
            default -> throw new IllegalArgumentException("Unknown wizard command: " + commandName);
        };
    }

    /** Runs the numbered wizard loop starting in the given mode. */
    public int runLoop(EntryMode mode) {
        try {
            if (mode == EntryMode.PEER) {
                return runPeerMenu();
            }
            return runUnifiedMenu(mode);
        } catch (IOException e) {
            out.println("Wizard error: " + e.getMessage());
            return 1;
        }
    }

    // ── Unified Sync & Sources Menu ─────────────────────────────────────────

    private record TargetOption(String kind, String id, String label, String type, String ref, String mode,
                                List<String> components, String detail) { }

    private int runUnifiedMenu(EntryMode mode) throws IOException {
        while (true) {
            out.println();
            out.println(mode == EntryMode.SOURCES
                    ? "=== Kompile Sources & Peers ==="
                    : "=== Kompile Sync — Peers & Sources ===");

            HarnessSourceService sourceService = new HarnessSourceService(home, workDir);
            SyncPeerStore peerStore = new SyncPeerStore(home);
            HarnessSourceConfig sourceCfg = safeSourceConfig();
            ObjectNode listener = safeLocalPeerStatus();

            boolean listening = listener.path("listening").asBoolean(false);
            String listenerSummary = listening
                    ? "Listening on " + listener.path("bind").asText("127.0.0.1") + ":" + listener.path("port").asInt()
                      + " (PID " + listener.path("pid").asLong() + ")"
                    : "Stopped";
            out.println("Local TLS Peer Listener: " + listenerSummary);
            if (listener.path("duplicateInstancesDetected").asBoolean(false)) {
                out.println("WARNING: " + listener.path("duplicateInstanceWarning").asText(
                        "Multiple Kompile web/chat instances are sharing this Kompile home directory; they are not separate sync peers."));
            }
            out.println();

            List<TargetOption> targets = new ArrayList<>();
            Set<String> peerRefsAttached = new LinkedHashSet<>();
            Set<String> blobRefsAttached = new LinkedHashSet<>();

            // 1. Configured Harness Sources (instant config read — no host-wide transcript scan on redraw)
            for (Map.Entry<String, HarnessSourceConfig.SourceEntry> e : sourceCfg.sources.entrySet()) {
                String name = e.getKey();
                HarnessSourceConfig.SourceEntry s = e.getValue();
                if (s == null) continue;
                String type = s.type != null ? s.type : "";
                String ref = s.ref != null ? s.ref : "";
                String sMode = s.mode != null ? s.mode : HarnessSourceConfig.MODE_READ_WRITE;
                if (HarnessSourceConfig.TYPE_PEER.equals(type)) peerRefsAttached.add(ref);
                if (HarnessSourceConfig.TYPE_BLOB_STORE.equals(type)) blobRefsAttached.add(ref);
                List<String> comps = s.components != null ? s.components : List.of();
                String tag = "[source · " + type + " · " + sMode + (s.enabled ? "" : " · disabled") + "]";
                targets.add(new TargetOption("source", name, name + "  " + tag + "  -> " + ref,
                        type, ref, sMode, comps, s.description != null ? s.description : ""));
            }

            // 2. Paired Peers (TLS & SSH) not yet attached as sources
            for (String peerName : peerStore.listPeers()) {
                if (peerRefsAttached.contains(peerName)) continue;
                ObjectNode p = peerStore.loadPeer(peerName).orElse(null);
                if (p == null) continue;
                String addr = p.path("address").asText("");
                String ssh = p.path("ssh").asText("");
                String transport = !addr.isBlank() ? "tls · " + addr : (!ssh.isBlank() ? "ssh · " + ssh : "peer");
                boolean isSelf = PeerIdentityGuard.isSelfPeer(home, p);
                String badge = isSelf ? "[INVALID · same Kompile home · " + transport + "]" : "[peer · " + transport + "]";
                targets.add(new TargetOption("peer", peerName, peerName + "  " + badge,
                        "peer", peerName, "read-write", SyncCatalog.DEFAULT_COMPONENTS, ""));
            }

            // 3. Configured unattached Blob Stores (instant config read)
            for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : safeBlobConfig().stores.entrySet()) {
                String storeName = e.getKey();
                BlobStoreConfig.StoreEntry se = e.getValue();
                if (se == null || !se.enabled || blobRefsAttached.contains(storeName)) continue;
                String dMode = se.readOnly ? HarnessSourceConfig.MODE_READ_ONLY : HarnessSourceConfig.MODE_READ_WRITE;
                String detail = "Blob store '" + storeName + "' (provider=" + se.provider + ")";
                targets.add(new TargetOption("discovered", "blob-" + storeName,
                        "Attach blob-" + storeName + "  [blob-store · " + dMode + "]  — " + detail,
                        HarnessSourceConfig.TYPE_BLOB_STORE, storeName, dMode,
                        HarnessComponent.defaultSet().stream().map(HarnessComponent::id).toList(), detail));
            }

            List<String> menu = new ArrayList<>();
            for (TargetOption t : targets) {
                menu.add(t.label());
            }
            int idxPairTls = menu.size();
            menu.add("Pair a new TLS peer");
            int idxAddSsh = menu.size();
            menu.add("Add a new SSH peer");
            int idxAddSource = menu.size();
            menu.add("Add a new source (local directory / blob store / external harness)");
            int idxDiscover = menu.size();
            menu.add("Discover & attach external harnesses (Claude / Codex / Gemini / ...)");
            int idxListener = menu.size();
            menu.add("Manage local TLS peer listener (" + (listening ? "Running" : "Stopped") + ")");
            int idxSearch = menu.size();
            menu.add("Federated search across all sources");
            int idxExit = menu.size();
            menu.add("Exit");

            Integer pick = promptNumberedChoice("Select a peer, source, or action", menu, menu.size());
            if (pick == null || pick == idxExit) {
                return 0;
            }
            if (pick < targets.size()) {
                TargetOption chosen = targets.get(pick);
                int rc = switch (chosen.kind()) {
                    case "peer" -> handlePeerTarget(chosen.id(), peerStore);
                    case "source" -> handleSourceTarget(chosen, sourceService, peerStore);
                    case "discovered" -> handleDiscoveredTarget(chosen, sourceService, peerStore);
                    default -> 0;
                };
                if (rc != 0) return rc;
            } else if (pick == idxPairTls) {
                runPairTlsPeerFlow(sourceService);
            } else if (pick == idxAddSsh) {
                runAddSshPeerFlow(peerStore);
            } else if (pick == idxAddSource) {
                runAddSourceFlow(sourceService);
            } else if (pick == idxDiscover) {
                runDiscoverExternalFlow(sourceService, peerStore);
            } else if (pick == idxListener) {
                runPeerMenu();
            } else if (pick == idxSearch) {
                runSearchFlow(sourceService, "all");
            }
        }
    }

    // ── Target Handlers ─────────────────────────────────────────────────────

    private int handleDiscoveredTarget(TargetOption chosen, HarnessSourceService sourceService,
                                       SyncPeerStore peerStore) throws IOException {
        Integer confirm = promptNumberedChoice("Attach discovered backend '" + chosen.id() + "'?",
                List.of("Attach as source and open", "Back"), 2);
        if (confirm == null || confirm != 0) return 0;
        try {
            sourceService.addSource(chosen.id(), chosen.type(), chosen.ref(), chosen.mode(),
                    chosen.components(), 100, "", true, null, chosen.detail());
            out.println("Attached source '" + chosen.id() + "'.");
            return handleSourceTarget(new TargetOption("source", chosen.id(), chosen.id(),
                    chosen.type(), chosen.ref(), chosen.mode(), chosen.components(), chosen.detail()),
                    sourceService, peerStore);
        } catch (Exception e) {
            out.println("Could not attach '" + chosen.id() + "': " + e.getMessage());
            return 0;
        }
    }

    private int handleSourceTarget(TargetOption source, HarnessSourceService sourceService,
                                   SyncPeerStore peerStore) throws IOException {
        boolean isPeerSource = "peer".equals(source.type());
        boolean writable = !"read-only".equals(source.mode());

        while (true) {
            out.println();
            out.println("Source: " + source.id() + " (" + source.type() + ", " + source.mode() + ", ref=" + source.ref() + ")");
            List<String> actions = new ArrayList<>();
            List<String> actionKeys = new ArrayList<>();
            if (isPeerSource) {
                actions.add("Full peer sync (bidirectional / artifacts / conflict-aware)");
                actionKeys.add("peer-sync");
            }
            actions.add("Pull components into local Kompile home");
            actionKeys.add("pull");
            if (writable) {
                actions.add("Push local components to this source");
                actionKeys.add("push");
            }
            actions.add("Browse items by component");
            actionKeys.add("browse");
            actions.add("Search inside this source");
            actionKeys.add("search");
            actions.add("Test connectivity");
            actionKeys.add("test");
            actions.add("Back");
            actionKeys.add("back");

            Integer pick = promptNumberedChoice("Choose action for '" + source.id() + "'", actions, actions.size());
            if (pick == null || "back".equals(actionKeys.get(pick))) return 0;

            String key = actionKeys.get(pick);
            switch (key) {
                case "peer-sync" -> {
                    int rc = handlePeerTarget(source.ref(), peerStore);
                    if (rc != 0) return rc;
                }
                case "pull", "push" -> runSourceTransferFlow(source, sourceService, "push".equals(key));
                case "browse" -> runBrowseFlow(source, sourceService);
                case "search" -> runSearchFlow(sourceService, source.id());
                case "test" -> {
                    ObjectNode res = sourceService.test(source.id());
                    out.println(res.toPrettyString());
                }
                default -> { }
            }
        }
    }

    private void runSourceTransferFlow(TargetOption source, HarnessSourceService sourceService, boolean isPush) throws IOException {
        List<String> available = source.components().isEmpty() ? SOURCE_FAMILIES : source.components();
        List<String> picked = pickSourceComponents(available);
        if (picked == null || picked.isEmpty()) return;

        Integer modePick = promptNumberedChoice(
                (isPush ? "Push to '" : "Pull from '") + source.id() + "' (" + String.join(", ", picked) + ")",
                List.of("Preview plan only (dry-run)", "Apply now", "Back"), 3);
        if (modePick == null || modePick == 2) return;

        boolean dryRun = modePick == 0;
        Set<HarnessComponent> compSet = HarnessComponent.parseSet(picked);
        try {
            ObjectNode res = isPush
                    ? sourceService.push(source.id(), compSet, List.of(), dryRun, !dryRun)
                    : sourceService.pull(source.id(), compSet, List.of(), dryRun, !dryRun);
            out.println((dryRun ? "Preview: " : "Applied: ") + res.path("itemCount").asInt()
                    + " item(s) (" + res.path("direction").asText() + " · " + source.id() + ").");
            if (dryRun && res.path("itemCount").asInt() > 0) {
                Integer applyNow = promptNumberedChoice("Apply this transfer now?",
                        List.of("Apply now", "Back"), 2);
                if (applyNow != null && applyNow == 0) {
                    ObjectNode applied = isPush
                            ? sourceService.push(source.id(), compSet, List.of(), false, true)
                            : sourceService.pull(source.id(), compSet, List.of(), false, true);
                    out.println("Applied: " + applied.path("itemCount").asInt() + " item(s).");
                }
            }
        } catch (Exception e) {
            out.println("Transfer failed: " + e.getMessage());
        }
    }

    private void runBrowseFlow(TargetOption source, HarnessSourceService sourceService) throws IOException {
        List<String> available = source.components().isEmpty() ? SOURCE_FAMILIES : source.components();
        List<String> choices = new ArrayList<>(available);
        choices.add("Back");
        Integer pick = promptNumberedChoice("Browse which component in '" + source.id() + "'?", choices, choices.size());
        if (pick == null || pick == available.size()) return;
        HarnessComponent comp = HarnessComponent.parse(available.get(pick));
        try {
            ObjectNode res = sourceService.listItems(source.id(), comp, "", "", 0, 25);
            out.println("Showing " + res.path("count").asInt() + " of " + res.path("totalCount").asInt()
                    + " item(s) in " + source.id() + "/" + comp.id() + ":");
            for (JsonNode item : res.path("items")) {
                out.println("  - " + item.path("path").asText() + " (" + item.path("size").asLong() + " bytes)");
            }
        } catch (Exception e) {
            out.println("Browse failed: " + e.getMessage());
        }
    }

    private void runSearchFlow(HarnessSourceService sourceService, String scopeSource) throws IOException {
        String query = promptLine("Search query (blank to cancel): ");
        if (query == null || query.isBlank()) return;
        try {
            ObjectNode res = sourceService.search(query.trim(),
                    Set.of(HarnessComponent.MEMORIES, HarnessComponent.TRANSCRIPTS, HarnessComponent.SKILLS, HarnessComponent.ROLES),
                    scopeSource, scopeSource == null, false, 20);
            out.println(HarnessSourceService.formatSearchText(res));
        } catch (Exception e) {
            out.println("Search failed: " + e.getMessage());
        }
    }

    // ── Peer Sync Flow (All Numbered) ───────────────────────────────────────

    private int handlePeerTarget(String peerName, SyncPeerStore peerStore) throws IOException {
        ObjectNode peerDoc = peerStore.loadPeer(peerName).orElse(null);
        boolean isTls = peerDoc != null && !peerDoc.path("address").asText("").isBlank();
        if (PeerIdentityGuard.isSelfPeer(home, peerDoc)) {
            out.println();
            out.println("Peer '" + peerName + "' points to this same Kompile home and is not a valid sync peer.");
            Integer badPick = promptNumberedChoice("Choose action for invalid peer '" + peerName + "'",
                    List.of("Remove invalid peer registration", "Back"), 2);
            if (badPick != null && badPick == 0) {
                executor.execute("peer", "remove", peerName, "--yes");
            }
            return 0;
        }

        Integer actionPick = promptNumberedChoice("Choose action for peer '" + peerName + "'",
                List.of(
                        "Sync bidirectional (pull & push)",
                        "Pull from peer",
                        "Push to peer",
                        "Preview sync plan (dry-run)",
                        "Check peer status",
                        "Back"),
                6);
        if (actionPick == null || actionPick == 5) return 0;
        if (actionPick == 4) {
            if (isTls) {
                executor.execute("peer", "status", peerName);
            } else {
                executor.execute("sync", "status", peerName);
            }
            return 0;
        }

        String direction = switch (actionPick) {
            case 1 -> "pull";
            case 2 -> "push";
            default -> "both";
        };
        boolean initialDryRun = actionPick == 3;

        // Components preset (numbered)
        Integer compPick = promptNumberedChoice("Choose what to sync",
                List.of(
                        "Default (skills, memories, roles)",
                        "Portable + Transcripts (memories, transcripts, skills, roles, prompts, agents, config, extensions)",
                        "Runtime artifacts only (deploy Kompile jars/bundle)",
                        "Choose individual component families (toggle checklist)",
                        "Back"),
                5);
        if (compPick == null || compPick == 4) return 0;

        boolean artifactsOnly = compPick == 2;
        List<String> components;
        if (artifactsOnly) {
            components = List.of();
        } else if (compPick == 0) {
            components = SyncCatalog.DEFAULT_COMPONENTS;
        } else if (compPick == 1) {
            components = PORTABLE_WITH_TRANSCRIPTS;
        } else {
            components = pickToggleChecklist("Toggle component families to sync", LISTENER_FAMILIES, SyncCatalog.DEFAULT_COMPONENTS);
            if (components == null || components.isEmpty()) return 0;
        }

        // Runtime artifacts (numbered)
        List<String> artifacts = List.of();
        String backend = "auto";
        if (artifactsOnly) {
            artifacts = pickArtifactBundle(false);
            if (artifacts == null || artifacts.isEmpty()) return 0;
            backend = pickBackendProfile();
            if (backend == null) return 0;
        } else {
            artifacts = pickArtifactBundle(true);
            if (artifacts == null) return 0;
            if (!artifacts.isEmpty()) {
                backend = pickBackendProfile();
                if (backend == null) return 0;
            }
        }

        // Scope (numbered) — artifacts & sensitive families require global scope
        SyncScope scope = SyncScope.global();
        if (artifacts.isEmpty() && !SyncCatalog.includesSensitive(components)) {
            Integer scopePick = promptNumberedChoice("Sync scope",
                    List.of("Global (" + home + ")", "Current project (" + workDir + ")", "Back"), 3);
            if (scopePick == null || scopePick == 2) return 0;
            if (scopePick == 1) {
                scope = SyncScope.project(workDir.toString());
            }
        }

        if (!components.isEmpty() && SyncCatalog.includesSensitive(components)) {
            out.println(SyncCatalog.HARNESS_WARNING);
            Integer consent = promptNumberedChoice("Authorize transfer of potentially sensitive files?",
                    List.of("Yes, authorize", "No, cancel"), 2);
            if (consent == null || consent != 0) return 0;
        }

        boolean dryRun = initialDryRun;
        if (!initialDryRun) {
            out.println();
            out.println("Summary:");
            out.println("  Peer:       " + peerName + (isTls ? " (TLS)" : " (SSH)"));
            out.println("  Direction:  " + direction);
            out.println("  Scope:      " + (scope.isProject() ? "project:" + scope.projectId() : "global"));
            out.println("  Components: " + (components.isEmpty() ? "(none — artifacts only)" : String.join(", ", components)));
            if (!artifacts.isEmpty()) {
                out.println("  Artifacts:  " + String.join(", ", artifacts) + " (backend=" + backend + ")");
            }
            Integer confirm = promptNumberedChoice("Proceed?",
                    List.of("Apply now", "Preview only (dry-run)", "Cancel"), 3);
            if (confirm == null || confirm == 2) return 0;
            dryRun = confirm == 1;
        }

        if (isTls) {
            return executor.execute("peer", toPeerSyncArgs(peerName, components, artifacts, artifactsOnly, backend, direction, dryRun));
        }
        return executor.execute("sync", toSyncArgs(peerName, components, artifacts, artifactsOnly, backend, scope, direction, dryRun));
    }

    // ── Bare `kompile peer` Numbered Menu ───────────────────────────────────

    private int runPeerMenu() throws IOException {
        HarnessSourceService sourceService = new HarnessSourceService(home, workDir);
        SyncPeerStore peerStore = new SyncPeerStore(home);
        while (true) {
            ObjectNode status = safeLocalPeerStatus();
            boolean listening = status.path("listening").asBoolean(false);
            boolean idInit = status.path("localIdentityInitialized").asBoolean(false);

            out.println();
            out.println("=== Kompile TLS Peer Manager ===");
            out.println("Local TLS Identity: " + (idInit ? "Initialized (" + abbreviate(status.path("localFingerprint").asText("")) + ")" : "Not initialized"));
            out.println("Local Peer Listener: " + (listening
                    ? "Listening on " + status.path("bind").asText("127.0.0.1") + ":" + status.path("port").asInt() + " (PID " + status.path("pid").asLong() + ")"
                    : "Stopped"));

            List<String> menu = List.of(
                    "Show local TLS identity, fingerprint & pairing command",
                    "Initialize local TLS identity",
                    "Start local TLS peer listener",
                    "Stop local TLS peer listener",
                    "Pair / add a remote TLS peer",
                    "List & check paired peers",
                    "Sync with a peer",
                    "Start bootstrap HTTP installer (serve-install)",
                    "Back / Exit");

            Integer pick = promptNumberedChoice("Select a peer action", menu, menu.size());
            if (pick == null || pick == 8) return 0;

            switch (pick) {
                case 0 -> {
                    out.println(status.toPrettyString());
                    if (idInit && !status.path("localFingerprint").asText("").isBlank()) {
                        int port = listening && status.path("port").asInt(0) > 0 ? status.path("port").asInt() : 7337;
                        out.println("Pair from another box (auto-pull when broadcast is enabled):");
                        out.println("  kompile peer add <name> --address tls://<this-host>:" + port + " --yes");
                        out.println("Or manual strict pairing (copy token file locally with chmod 600):");
                        out.println("  kompile peer add <name> --address tls://<this-host>:" + port
                                + " --fingerprint " + status.path("localFingerprint").asText()
                                + " --token-file <local-copy-of-token-file> --yes");
                    }
                }
                case 1 -> executor.execute("peer", "init", "--yes");
                case 2 -> runStartListenerFlow(idInit);
                case 3 -> executor.execute("peer", "stop", "--yes");
                case 4 -> runPairTlsPeerFlow(sourceService);
                case 5 -> runListAndCheckPeersFlow(peerStore);
                case 6 -> {
                    List<String> peers = peerStore.listPeers();
                    if (peers.isEmpty()) {
                        out.println("No paired peers yet. Choose option 5 to pair a remote TLS peer.");
                    } else {
                        List<String> choices = new ArrayList<>(peers);
                        choices.add("Back");
                        Integer p = promptNumberedChoice("Select peer to sync with", choices, choices.size());
                        if (p != null && p < peers.size()) {
                            handlePeerTarget(peers.get(p), peerStore);
                        }
                    }
                }
                case 7 -> runServeInstallFlow();
                default -> { }
            }
        }
    }

    private void runStartListenerFlow(boolean idInit) throws IOException {
        if (!idInit) {
            Integer initPick = promptNumberedChoice("Local TLS identity is not initialized yet. Initialize now?",
                    List.of("Yes, initialize TLS identity and continue", "Cancel"), 2);
            if (initPick == null || initPick != 0) return;
            int rc = executor.execute("peer", "init", "--yes");
            if (rc != 0) return;
        }
        Integer bindPick = promptNumberedChoice("Listener bind address",
                List.of("127.0.0.1 (local / tunnel only)", "0.0.0.0 (LAN / remote peers)", "Back"), 3);
        if (bindPick == null || bindPick == 2) return;
        String bind = bindPick == 1 ? "0.0.0.0" : "127.0.0.1";

        String portStr = promptLine("TLS port [7337]: ");
        int port = 7337;
        if (portStr != null && !portStr.isBlank()) {
            try {
                port = Integer.parseInt(portStr.trim());
                if (port < 1 || port > 65535) throw new NumberFormatException();
            } catch (NumberFormatException bad) {
                out.println("Invalid port; cancelled.");
                return;
            }
        }

        Integer famPick = promptNumberedChoice("Exposed non-secret component families",
                List.of(
                        "Default (skills, memories, roles)",
                        "Portable + Transcripts (memories, transcripts, skills, roles, prompts, agents, config, extensions)",
                        "Choose individual families (toggle checklist)",
                        "Back"),
                4);
        if (famPick == null || famPick == 3) return;
        List<String> comps;
        if (famPick == 0) comps = SyncCatalog.DEFAULT_COMPONENTS;
        else if (famPick == 1) comps = PORTABLE_WITH_TRANSCRIPTS;
        else {
            comps = pickToggleChecklist("Toggle families to expose", LISTENER_FAMILIES, SyncCatalog.DEFAULT_COMPONENTS);
            if (comps == null || comps.isEmpty()) return;
        }

        List<String> perms = pickToggleChecklist("Optional listener capabilities",
                List.of("remote-search", "runtime-artifacts", "allow-delete", "advisory-judge"),
                List.of("remote-search"));
        if (perms == null) return;

        List<String> args = new ArrayList<>(List.of(
                "listen", "--bind", bind, "--port", Integer.toString(port),
                "--only", String.join(",", comps)));
        if (!perms.contains("remote-search")) args.add("--no-search");
        if (perms.contains("runtime-artifacts")) args.add("--allow-artifacts");
        if (perms.contains("allow-delete")) args.add("--allow-delete");
        if (perms.contains("advisory-judge")) args.add("--allow-judge");
        args.add("--yes");

        executor.execute("peer", args.toArray(String[]::new));
    }

    private void runServeInstallFlow() throws IOException {
        Integer bindPick = promptNumberedChoice("Bootstrap HTTP bind address",
                List.of("0.0.0.0 (LAN / remote machines)", "127.0.0.1 (local only)", "Back"), 3);
        if (bindPick == null || bindPick == 2) return;
        String bind = bindPick == 0 ? "0.0.0.0" : "127.0.0.1";
        String portStr = promptLine("HTTP port [8765]: ");
        String port = (portStr == null || portStr.isBlank()) ? "8765" : portStr.trim();
        executor.execute("peer", "serve-install", "--bind", bind, "--port", port, "--yes");
    }

    private void runListAndCheckPeersFlow(SyncPeerStore peerStore) throws IOException {
        List<String> peers = peerStore.listPeers();
        if (peers.isEmpty()) {
            out.println("No paired peers registered yet.");
            return;
        }
        List<String> choices = new ArrayList<>();
        for (String name : peers) {
            ObjectNode p = peerStore.loadPeer(name).orElse(null);
            String target = p == null ? "" : p.path("address").asText(p.path("ssh").asText(""));
            choices.add(name + "  (" + target + ")");
        }
        choices.add("Back");
        Integer pick = promptNumberedChoice("Select a peer to check live status", choices, choices.size());
        if (pick == null || pick == peers.size()) return;
        executor.execute("peer", "status", peers.get(pick));
    }

    // ── Add / Pair Flows ────────────────────────────────────────────────────

    private void runPairTlsPeerFlow(HarnessSourceService sourceService) throws IOException {
        Integer method = promptNumberedChoice("How would you like to connect this TLS peer?",
                List.of(
                        "Scan LAN for broadcasting Kompile peers (auto-discover & auto-pull credentials)",
                        "Enter peer host/address only (tls://host:port — auto-pull fingerprint & token)",
                        "Manual pairing (address + fingerprint + local token file)",
                        "Back"),
                1);
        if (method == null || method == 3) return;

        String name;
        String address;
        String fingerprint = null;
        String tokenFile = null;

        if (method == 0) {
            out.println("Scanning LAN for broadcasting Kompile peers...");
            List<ObjectNode> found = PeerDiscovery.scan(home, PeerDiscovery.DEFAULT_UDP_PORT, 1200);
            if (found.isEmpty()) {
                out.println("No broadcasting Kompile peers found on the LAN.");
                out.println("Make sure the remote peer is listening with broadcast enabled, or choose option 2 to connect by tls://host:port.");
                return;
            }
            List<String> rows = new ArrayList<>();
            for (ObjectNode d : found) {
                String backend = d.path("backendProfile").asText("");
                String platform = d.path("platform").asText("");
                String backendInfo = !backend.isBlank()
                        ? " · " + (!platform.isBlank() ? platform + " / " : "") + backend
                        : "";
                String label = d.path("suggestedName").asText("peer") + "  (" + d.path("address").asText()
                        + backendInfo
                        + (d.path("alreadyPaired").asBoolean(false) ? " · already paired as " + d.path("pairedName").asText() : "")
                        + ")";
                rows.add(label);
            }
            rows.add("Back");
            Integer picked = promptNumberedChoice("Select a discovered peer to connect", rows, rows.size());
            if (picked == null || picked >= found.size()) return;
            ObjectNode chosen = found.get(picked);
            String suggested = chosen.path("suggestedName").asText("peer");
            String enteredName = promptLine("Peer name [" + suggested + "]: ");
            if (enteredName == null) return;
            name = enteredName.isBlank() ? suggested : enteredName.trim();
            address = chosen.path("address").asText();
        } else {
            String rawName = promptLine("Peer name (e.g. bazzite): ");
            if (rawName == null || rawName.isBlank()) return;
            name = rawName.trim();
            String rawAddr = promptLine("Peer TLS address (tls://host:port): ");
            if (rawAddr == null || rawAddr.isBlank()) return;
            address = rawAddr.trim();
            if (method == 2) {
                String rawFp = promptLine("Trusted SHA-256 fingerprint (leave blank to auto-pull): ");
                if (rawFp == null) return;
                fingerprint = rawFp.trim();
                String rawTok = promptLine("Private local token file path (leave blank to auto-pull): ");
                if (rawTok == null) return;
                tokenFile = rawTok.trim();
            }
        }

        Integer attach = promptNumberedChoice("Also attach this peer as a Harness Source for browse & federated search?",
                List.of("Yes, pair and attach as source", "Pair peer only", "Cancel"), 1);
        if (attach == null || attach == 2) return;

        List<String> cmdArgs = new ArrayList<>(List.of("add", name, "--address", address));
        if (fingerprint != null && !fingerprint.isBlank()) {
            cmdArgs.add("--fingerprint");
            cmdArgs.add(fingerprint);
        }
        if (tokenFile != null && !tokenFile.isBlank()) {
            cmdArgs.add("--token-file");
            cmdArgs.add(tokenFile);
        }
        cmdArgs.add("--yes");

        int rc = executor.execute("peer", cmdArgs.toArray(String[]::new));
        if (rc == 0 && attach == 0) {
            try {
                sourceService.addSource("peer-" + name, HarnessSourceConfig.TYPE_PEER, name,
                        HarnessSourceConfig.MODE_READ_WRITE, null, 100, "", true, null, "TLS peer " + name);
                out.println("Attached Harness Source 'peer-" + name + "'.");
            } catch (Exception e) {
                out.println("Peer paired, but attaching as source failed: " + e.getMessage());
            }
        }
    }

    private void runAddSshPeerFlow(SyncPeerStore peerStore) throws IOException {
        String name = promptLine("Peer name: ");
        if (name == null || name.isBlank()) return;
        String ssh = promptLine("SSH target (user@host or ~/.ssh/config alias): ");
        if (ssh == null || ssh.isBlank()) return;
        try {
            saveSshPeer(peerStore, name.trim(), ssh.trim());
            out.println("SSH peer '" + name.trim() + "' saved (" + ssh.trim() + ").");
        } catch (IOException e) {
            out.println("Could not save SSH peer: " + e.getMessage());
        }
    }

    private void runAddSourceFlow(HarnessSourceService sourceService) throws IOException {
        Integer typePick = promptNumberedChoice("Select source type",
                List.of("Local directory (local-dir)", "Configured blob store (blob-store)", "External harness (external-harness)", "TLS peer (peer)", "Back"),
                5);
        if (typePick == null || typePick == 4) return;
        String type = switch (typePick) {
            case 0 -> HarnessSourceConfig.TYPE_LOCAL_DIR;
            case 1 -> HarnessSourceConfig.TYPE_BLOB_STORE;
            case 2 -> HarnessSourceConfig.TYPE_EXTERNAL_HARNESS;
            default -> HarnessSourceConfig.TYPE_PEER;
        };
        String name = promptLine("Source name (e.g. shared-notes): ");
        if (name == null || name.isBlank()) return;
        String ref;
        if (HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(type)) {
            List<String> adapters = List.of("claude-code", "codex", "gemini", "opencode", "pi", "qwen");
            List<String> adapterChoices = new ArrayList<>(adapters);
            adapterChoices.add("Back");
            Integer adapterPick = promptNumberedChoice("Select external harness adapter", adapterChoices, adapterChoices.size());
            if (adapterPick == null || adapterPick == adapters.size()) return;
            ref = adapters.get(adapterPick);
        } else {
            String refPrompt = switch (type) {
                case HarnessSourceConfig.TYPE_LOCAL_DIR -> "Directory path: ";
                case HarnessSourceConfig.TYPE_BLOB_STORE -> "Blob store name: ";
                default -> "Registered peer name: ";
            };
            ref = promptLine(refPrompt);
            if (ref == null || ref.isBlank()) return;
        }

        String mode = HarnessSourceConfig.MODE_READ_ONLY;
        if (!HarnessSourceConfig.TYPE_EXTERNAL_HARNESS.equals(type)) {
            Integer modePick = promptNumberedChoice("Access mode",
                    List.of("Read & write (read-write)", "Read only (read-only)", "Write only (write-only)"), 1);
            if (modePick == null) return;
            mode = switch (modePick) {
                case 0 -> HarnessSourceConfig.MODE_READ_WRITE;
                case 2 -> HarnessSourceConfig.MODE_WRITE_ONLY;
                default -> HarnessSourceConfig.MODE_READ_ONLY;
            };
        }
        try {
            sourceService.addSource(name.trim(), type, ref.trim(), mode, null, 100, "", true, null, "");
            out.println("Added source '" + name.trim() + "' (" + type + ").");
        } catch (Exception e) {
            out.println("Could not add source: " + e.getMessage());
        }
    }

    // ── Numbered Picker Helpers ─────────────────────────────────────────────

    private List<String> pickSourceComponents(List<String> available) throws IOException {
        Integer preset = promptNumberedChoice("Select components",
                List.of(
                        "All supported (" + String.join(", ", available) + ")",
                        "Memories & Transcripts",
                        "Skills, Roles & Prompts",
                        "Choose individual components (toggle checklist)",
                        "Back"),
                5);
        if (preset == null || preset == 4) return null;
        if (preset == 0) return available;
        if (preset == 1) return available.stream().filter(c -> c.equals("memories") || c.equals("transcripts")).toList();
        if (preset == 2) return available.stream().filter(c -> c.equals("skills") || c.equals("roles") || c.equals("prompts")).toList();
        return pickToggleChecklist("Toggle components", available, available);
    }

    private List<String> pickArtifactBundle(boolean allowNone) throws IOException {
        List<String> labels = new ArrayList<>();
        List<List<String>> bundles = new ArrayList<>();
        if (allowNone) {
            labels.add("None (state sync only)");
            bundles.add(List.of());
        }
        labels.add("Native runtime + backend libraries (runtime: local-runtime + backend-libs)");
        bundles.add(List.of("runtime"));
        labels.add("Local ML/Graph native runtime companion (local-runtime)");
        bundles.add(List.of("local-runtime"));
        labels.add("Native backend libraries only (backend-libs)");
        bundles.add(List.of("backend-libs"));
        labels.add("CLI Plugins / Extensions (plugins)");
        bundles.add(List.of("plugins"));
        labels.add("Slim CLI + Web Harness (harness: cli-harness + chat-harness)");
        bundles.add(List.of("harness"));
        labels.add("Full CLI bundle (cli-all)");
        bundles.add(List.of("cli-all"));
        labels.add("Back");

        Integer pick = promptNumberedChoice("Runtime artifacts, libraries, or plugins to transfer", labels, 1);
        if (pick == null || pick == labels.size() - 1) return null;
        return bundles.get(pick);
    }

    private String pickBackendProfile() throws IOException {
        List<String> labels = List.of(
                "Auto-detect target backend (auto)",
                "CPU (cpu)",
                "CUDA 12.9 (cuda-12.9)",
                "Vulkan (vulkan)",
                "AMD ZLUDA (zluda)",
                "Back");
        List<String> values = List.of("auto", "cpu", "cuda-12.9", "vulkan", "zluda");
        Integer pick = promptNumberedChoice("Target backend profile", labels, 1);
        if (pick == null || pick == values.size()) return null;
        return values.get(pick);
    }

    private List<String> pickToggleChecklist(String title, List<String> options, List<String> initial) throws IOException {
        Map<String, Boolean> selected = new LinkedHashMap<>();
        for (String opt : options) {
            selected.put(opt, initial.contains(opt));
        }
        while (true) {
            List<String> rows = new ArrayList<>();
            for (String opt : options) {
                rows.add((Boolean.TRUE.equals(selected.get(opt)) ? "[x] " : "[ ] ") + opt);
            }
            int idxDone = rows.size();
            rows.add("Done — confirm selection");
            int idxCancel = rows.size();
            rows.add("Back / Cancel");

            Integer pick = promptNumberedChoice(title, rows, idxDone + 1);
            if (pick == null || pick == idxCancel) return null;
            if (pick == idxDone) {
                return options.stream().filter(o -> Boolean.TRUE.equals(selected.get(o))).toList();
            }
            String key = options.get(pick);
            selected.put(key, !Boolean.TRUE.equals(selected.get(key)));
        }
    }

    /**
     * Renders a 1-based numbered list and returns the 0-based selected index, or {@code null} on EOF.
     */
    Integer promptNumberedChoice(String prompt, List<String> options, int defaultOneBased) throws IOException {
        while (true) {
            out.println();
            out.println(prompt + ":");
            for (int i = 0; i < options.size(); i++) {
                out.println("  " + (i + 1) + ". " + options.get(i));
            }
            out.print("Enter number [1-" + options.size() + "] (default " + defaultOneBased + "): ");
            out.flush();
            String raw = in.readLine();
            if (raw == null) return null;
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return Math.max(0, Math.min(options.size() - 1, defaultOneBased - 1));
            }
            try {
                int num = Integer.parseInt(trimmed);
                if (num >= 1 && num <= options.size()) {
                    return num - 1;
                }
            } catch (NumberFormatException ignored) {
                // Re-prompt below.
            }
            out.println("Please enter a number between 1 and " + options.size() + ".");
        }
    }

    private String promptLine(String prompt) throws IOException {
        out.print(prompt);
        out.flush();
        return in.readLine();
    }

    // ── Utilities ───────────────────────────────────────────────────────────

    private void runDiscoverExternalFlow(HarnessSourceService sourceService, SyncPeerStore peerStore) throws IOException {
        out.println("Scanning for local external harnesses and backends...");
        ObjectNode status = safeStatus(sourceService);
        JsonNode discoveredArr = status.path("discovered");
        List<TargetOption> found = new ArrayList<>();
        if (discoveredArr.isArray()) {
            for (JsonNode d : discoveredArr) {
                if (d.path("alreadyAttached").asBoolean(false)) continue;
                String suggested = d.path("suggestedName").asText();
                String type = d.path("type").asText();
                String ref = d.path("ref").asText();
                String dMode = d.path("mode").asText("read-only");
                List<String> comps = jsonStringList(d.path("components"));
                found.add(new TargetOption("discovered", suggested,
                        suggested + "  [" + type + " · " + dMode + "]  — " + d.path("detail").asText(""),
                        type, ref, dMode, comps, d.path("detail").asText("")));
            }
        }
        if (found.isEmpty()) {
            out.println("No additional unattached backends discovered.");
            return;
        }
        List<String> choices = new ArrayList<>();
        for (TargetOption t : found) choices.add("Attach " + t.label());
        choices.add("Back");
        Integer pick = promptNumberedChoice("Discovered backends", choices, choices.size());
        if (pick == null || pick >= found.size()) return;
        handleDiscoveredTarget(found.get(pick), sourceService, peerStore);
    }

    private HarnessSourceConfig safeSourceConfig() {
        try {
            return HarnessSourceConfig.load(home);
        } catch (Exception e) {
            return new HarnessSourceConfig();
        }
    }

    private BlobStoreConfig safeBlobConfig() {
        try {
            return BlobStoreConfig.load(BlobStoreConfig.configFile(home));
        } catch (Exception e) {
            return new BlobStoreConfig();
        }
    }

    private ObjectNode safeStatus(HarnessSourceService service) {
        try {
            return service.status();
        } catch (Exception e) {
            return SyncProtocol.mapper().createObjectNode().put("ok", false);
        }
    }

    private ObjectNode safeLocalPeerStatus() {
        CoordinationStateManager coord = new CoordinationStateManager(workDir, "sync-wizard", SyncProtocol.mapper());
        try {
            ObjectNode args = SyncProtocol.mapper().createObjectNode().put("action", "local_status");
            return new PeerService(home, workDir, coord).execute(args);
        } catch (Exception e) {
            return SyncProtocol.mapper().createObjectNode().put("ok", false).put("listening", false);
        } finally {
            coord.shutdown();
        }
    }

    private static void saveSshPeer(SyncPeerStore store, String name, String ssh) throws IOException {
        if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]*")) {
            throw new IOException("Invalid peer name: " + name);
        }
        if (!SyncTransport.isValidSshTarget(ssh)) {
            throw new IOException("Invalid SSH target (expected user@host or SSH host alias): " + ssh);
        }
        ObjectNode peer = SyncProtocol.mapper().createObjectNode();
        peer.put("name", name);
        peer.put("ssh", ssh);
        peer.put("addedAt", Instant.now().toString());
        store.savePeer(name, peer);
    }

    private static List<String> jsonStringList(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(n -> {
                String s = n.asText("");
                if (!s.isBlank()) out.add(s);
            });
        }
        return out;
    }

    private static String abbreviate(String fp) {
        if (fp == null || fp.length() <= 16) return fp == null ? "" : fp;
        return fp.substring(0, 12) + "…";
    }

    static String[] toSyncArgs(String peer, List<String> components, List<String> artifacts,
                               boolean artifactsOnly, String backend, SyncScope scope,
                               String direction, boolean dryRun) {
        List<String> args = new ArrayList<>();
        args.add(peer);
        if (artifactsOnly) {
            args.add("--artifacts-only");
        } else if (!components.isEmpty()) {
            args.add("--only");
            args.add(String.join(",", components));
        }
        if (!artifacts.isEmpty()) {
            args.add("--artifacts");
            args.add(String.join(",", artifacts));
            args.add("--backend");
            args.add(backend);
        }
        args.add("--scope");
        args.add(scope.isProject() ? "project:" + scope.projectId() : "global");
        args.add("--direction");
        args.add(direction);
        if (dryRun) {
            args.add("--dry-run");
        } else {
            args.add("--yes");
        }
        return args.toArray(String[]::new);
    }

    static String[] toPeerSyncArgs(String peer, List<String> components, List<String> artifacts,
                                   boolean artifactsOnly, String backend, String direction, boolean dryRun) {
        List<String> args = new ArrayList<>();
        args.add("sync");
        args.add(peer);
        if (artifactsOnly) {
            args.add("--artifacts-only");
        } else if (!components.isEmpty()) {
            args.add("--only");
            args.add(String.join(",", components));
        }
        if (!artifacts.isEmpty()) {
            args.add("--artifacts");
            args.add(String.join(",", artifacts));
            args.add("--backend");
            args.add(backend);
        }
        args.add("--direction");
        args.add(direction);
        if (!dryRun) {
            args.add("--apply");
            args.add("--yes");
        }
        return args.toArray(String[]::new);
    }
}
