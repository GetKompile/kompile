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
package ai.kompile.cli.main.onboarding;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.chat.aggregate.AggregateChatSourceService;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.GlobalBootstrap;
import ai.kompile.cli.main.chat.agent.HarnessInstaller;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.tools.ConversationImportTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.PeerTls;
import ai.kompile.cli.main.sync.SyncCatalog;
import ai.kompile.cli.main.sync.SyncPeerStore;
import ai.kompile.cli.main.sync.SyncProtocol;
import ai.kompile.core.agent.AgentInstallSpec;
import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Shared backend for the {@code onboarding} and {@code harness_manager} MCP tools and the
 * interactive {@code kompile onboard} wizard.
 *
 * <p>Provides one unified path to inspect a minimal install, auto-detect installed agent
 * harnesses, download missing harnesses via official vendor installers, import external
 * harness conversations into Kompile, and connect/federate with TLS peers.</p>
 */
public final class HarnessOnboardingService {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final List<String> STARTER_SYNC_COMPONENTS = List.of(
            SyncCatalog.SKILLS, SyncCatalog.MEMORIES, SyncCatalog.ROLES, SyncCatalog.CONFIG);

    private final Path home;
    private final Path workDir;
    private final CoordinationStateManager coordination;

    public HarnessOnboardingService(Path home, Path workDir, CoordinationStateManager coordination) {
        this.home = (home == null ? KompileHome.homeDirectory().toPath() : home).toAbsolutePath().normalize();
        this.workDir = (workDir == null ? Path.of(System.getProperty("user.dir")) : workDir).toAbsolutePath().normalize();
        this.coordination = coordination != null
                ? coordination
                : new CoordinationStateManager(this.workDir, "onboarding", SyncProtocol.mapper());
    }

    /** Full machine readiness snapshot: home, chat config, harnesses, conversation sources, peers, and recommendations. */
    public ObjectNode inspect(boolean probePeers) throws IOException {
        ObjectNode root = MAPPER.createObjectNode().put("ok", true);
        root.put("kompileHome", home.toString());
        root.put("workingDirectory", workDir.toString());
        boolean homeInit = Files.isDirectory(home) && Files.isDirectory(home.resolve("config"));
        root.put("homeInitialized", homeInit);
        boolean chatConfigured = Files.isRegularFile(home.resolve("chat-config.json"))
                || Files.isRegularFile(home.resolve("config").resolve("chat-config.json"));
        root.put("chatConfigured", chatConfigured);

        // 1. Harnesses
        ArrayNode harnessesArr = detectHarnessesArray();
        root.set("harnesses", harnessesArr);
        List<String> installedHarnesses = new ArrayList<>();
        List<String> missingInstallable = new ArrayList<>();
        for (JsonNode h : harnessesArr) {
            if (h.path("installed").asBoolean(false)) {
                installedHarnesses.add(h.path("command").asText());
            } else if (h.path("installable").asBoolean(false)) {
                missingInstallable.add(h.path("command").asText());
            }
        }
        root.put("installedHarnessCount", installedHarnesses.size());

        // 2. External conversation sources
        ArrayNode convSources = detectConversationSourcesArray();
        root.set("conversationSources", convSources);
        int totalImportableSessions = 0;
        List<String> availableSources = new ArrayList<>();
        for (JsonNode s : convSources) {
            if (s.path("available").asBoolean(false) && s.path("sessionCount").asInt(0) > 0) {
                totalImportableSessions += s.path("sessionCount").asInt(0);
                availableSources.add(s.path("source").asText() + " (" + s.path("sessionCount").asInt() + ")");
            }
        }
        root.put("importableConversationCount", totalImportableSessions);

        // 3. Peer identity + registered peers
        Path peerIdDir = home.resolve("peer").resolve("identity");
        boolean hasIdentity = Files.isRegularFile(peerIdDir.resolve("identity.p12"))
                && Files.isRegularFile(peerIdDir.resolve("password"));
        root.put("peerIdentityInitialized", hasIdentity);
        if (hasIdentity) {
            try {
                root.put("peerFingerprint",
                        PeerTls.fingerprint(peerIdDir.resolve("identity.p12"), peerIdDir.resolve("password")));
            } catch (Exception ignored) { }
        }

        SyncPeerStore peerStore = new SyncPeerStore(home);
        ArrayNode peersArr = root.putArray("peers");
        int tlsPeerCount = 0;
        PeerService peerService = probePeers ? new PeerService(home, workDir, coordination) : null;
        for (String name : peerStore.listPeers()) {
            Optional<ObjectNode> recOpt = peerStore.loadPeer(name);
            if (recOpt.isEmpty()) continue;
            ObjectNode rec = recOpt.get();
            ObjectNode p = peersArr.addObject().put("name", name);
            boolean isTls = rec.hasNonNull("address");
            p.put("type", isTls ? "tls" : "ssh");
            p.put("address", isTls ? rec.path("address").asText() : rec.path("ssh").asText(""));
            if (isTls) {
                tlsPeerCount++;
                if (probePeers && peerService != null) {
                    try {
                        ObjectNode st = peerService.execute(
                                MAPPER.createObjectNode().put("action", "status").put("peer", name));
                        p.put("reachable", st.path("ok").asBoolean(false));
                        if (st.has("searchableComponents")) p.set("searchableComponents", st.path("searchableComponents"));
                        p.put("allowArtifacts", st.path("allowArtifacts").asBoolean(false));
                        p.put("allowSearch", st.path("allowSearch").asBoolean(false));
                    } catch (Exception e) {
                        p.put("reachable", false);
                        p.put("error", e.getMessage() != null ? e.getMessage() : "unreachable");
                    }
                }
            }
        }
        root.put("tlsPeerCount", tlsPeerCount);

        // 4. Actionable recommendations
        ArrayNode recs = root.putArray("recommendations");
        if (!homeInit) {
            recs.add("Initialize Kompile home directory and default configs (onboarding action=auto_configure).");
        }
        if (installedHarnesses.isEmpty()) {
            recs.add("No external agent harnesses detected. Download one with harness_manager action=install (available: "
                    + String.join(", ", missingInstallable) + ").");
        } else if (!chatConfigured) {
            recs.add("Save a starter chat config using detected harness '" + installedHarnesses.get(0) + "'.");
        }
        if (totalImportableSessions > 0) {
            recs.add("Import " + totalImportableSessions + " existing conversation(s) from "
                    + String.join(", ", availableSources) + " using onboarding action=import_all.");
        }
        if (!hasIdentity) {
            recs.add("Initialize local peer TLS identity so this box can pair/listen for federated search and sync.");
        }
        if (tlsPeerCount == 0) {
            recs.add("Connect to a paired peer with onboarding action=connect_peer (or peer action=add) for federated search and sync without SSH.");
        }
        return root;
    }

    /** Detects every cataloged agent harness (installed path, managed state, size, official installer, login hint). */
    public ArrayNode detectHarnessesArray() {
        ArrayNode arr = MAPPER.createArrayNode();
        for (HarnessInstaller.HarnessStatus status : HarnessInstaller.inspectAll(false)) {
            ObjectNode item = arr.addObject();
            item.put("name", status.name());
            item.put("displayName", status.displayName());
            item.put("command", status.command());
            item.put("installed", status.installed());
            item.put("managedByKompile", status.managedByKompile());
            item.put("installLocation", status.installLocation());
            if (status.binaryPath() != null) {
                item.put("binaryPath", status.binaryPath());
            }
            item.put("managedDir", status.managedDir());
            item.put("sizeBytes", status.sizeBytes());
            if (status.version() != null && !status.version().isBlank()) {
                item.put("version", status.version());
            }
            item.put("installable", status.canInstall());
            item.put("canUpdate", status.canUpdate());
            item.put("canUninstall", status.canUninstall());
            if (status.installCommand() != null && !status.installCommand().isBlank()) {
                item.put("installCommand", status.installCommand());
            }
            if (status.updateCommand() != null && !status.updateCommand().isBlank()) {
                item.put("updateCommand", status.updateCommand());
            }
            if (status.loginHint() != null && !status.loginHint().isBlank()) {
                item.put("loginHint", status.loginHint());
            }
            if (status.description() != null && !status.description().isBlank()) {
                item.put("description", status.description());
            }
        }
        return arr;
    }

    /** Detects all external conversation stores (Claude Code, Codex, Gemini, OpenCode, Agy, Pi, Cursor, Aider, Cline, Continue, Qwen). */
    public ArrayNode detectConversationSourcesArray() {
        ArrayNode arr = MAPPER.createArrayNode();
        AggregateChatSourceService aggregate = new AggregateChatSourceService();
        for (SourceInfo info : aggregate.discoverAll()) {
            if ("kompile".equalsIgnoreCase(info.source())) {
                continue;
            }
            ObjectNode node = arr.addObject();
            node.put("source", info.source());
            node.put("path", info.path());
            node.put("available", info.available());
            node.put("sessionCount", info.sessionCount());
            if (info.reason() != null && !info.reason().isBlank()) {
                node.put("reason", info.reason());
            }
        }
        return arr;
    }

    /** Downloads/installs a harness via its official vendor installer declared in {@code cli-agents.json}. */
    public ObjectNode installHarness(String harnessName, boolean force, Consumer<String> progressOut) {
        Optional<AgentProvider> found = HarnessInstaller.find(harnessName);
        if (found.isEmpty()) {
            List<String> available = HarnessInstaller.installable().stream()
                    .map(AgentProvider::getCommand)
                    .toList();
            return MAPPER.createObjectNode()
                    .put("ok", false)
                    .put("error", "Unknown or unsupported harness '" + harnessName
                            + "'. Installable harnesses on this platform: " + String.join(", ", available));
        }
        AgentProvider agent = found.get();
        String before = detectBinary(agent);
        if (before != null && !force) {
            ObjectNode out = MAPPER.createObjectNode()
                    .put("ok", true)
                    .put("harness", agent.getCommand())
                    .put("displayName", agent.getDisplayName() != null ? agent.getDisplayName() : agent.getName())
                    .put("alreadyInstalled", true)
                    .put("binaryPath", before);
            if (agent.getInstall() != null && agent.getInstall().loginHint() != null) {
                out.put("loginHint", agent.getInstall().loginHint());
            }
            return out;
        }
        List<String> logLines = new ArrayList<>();
        Consumer<String> sink = line -> {
            logLines.add(line);
            if (progressOut != null) {
                progressOut.accept(line);
            }
        };
        String message = HarnessInstaller.install(agent, force, sink);
        String after = detectBinary(agent);
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", after != null)
                .put("harness", agent.getCommand())
                .put("displayName", agent.getDisplayName() != null ? agent.getDisplayName() : agent.getName())
                .put("alreadyInstalled", false)
                .put("message", message);
        if (after != null) {
            out.put("binaryPath", after);
        }
        if (agent.getInstall() != null && agent.getInstall().loginHint() != null) {
            out.put("loginHint", agent.getInstall().loginHint());
        }
        return out;
    }

    /** Updates an installed harness (or installs it into {@code ~/.kompile/harnesses} if absent). */
    public ObjectNode updateHarness(String harnessName, Consumer<String> progressOut) {
        Optional<AgentProvider> found = HarnessInstaller.find(harnessName);
        if (found.isEmpty()) {
            return MAPPER.createObjectNode()
                    .put("ok", false)
                    .put("error", "Unknown or non-installable harness '" + harnessName + "'");
        }
        HarnessInstaller.OperationResult res = HarnessInstaller.updateDetailed(found.get(), progressOut);
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", res.ok())
                .put("harness", res.harness())
                .put("displayName", res.displayName())
                .put("installed", res.installed())
                .put("updated", res.updated())
                .put("managedByKompile", res.managedByKompile())
                .put("sizeBytes", res.sizeBytes())
                .put("message", res.message());
        if (res.binaryPath() != null) out.put("binaryPath", res.binaryPath());
        if (res.previousVersion() != null && !res.previousVersion().isBlank()) out.put("previousVersion", res.previousVersion());
        if (res.version() != null && !res.version().isBlank()) out.put("version", res.version());
        if (res.loginHint() != null && !res.loginHint().isBlank()) out.put("loginHint", res.loginHint());
        return out;
    }

    /** Removes a Kompile-managed harness from {@code ~/.kompile/harnesses/<name>}. */
    public ObjectNode uninstallHarness(String harnessName) {
        Optional<AgentProvider> found = HarnessInstaller.findCataloged(harnessName);
        if (found.isEmpty()) {
            return MAPPER.createObjectNode()
                    .put("ok", false)
                    .put("error", "Unknown harness '" + harnessName + "'");
        }
        HarnessInstaller.OperationResult res = HarnessInstaller.uninstallDetailed(found.get());
        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", res.ok())
                .put("harness", res.harness())
                .put("displayName", res.displayName())
                .put("installed", res.installed())
                .put("managedByKompile", res.managedByKompile())
                .put("freedBytes", res.sizeBytes())
                .put("message", res.message());
        if (res.binaryPath() != null) out.put("binaryPath", res.binaryPath());
        return out;
    }

    /** Imports conversations from one source or from {@code all} detected external harnesses into Kompile. */
    public ObjectNode importConversations(List<String> requestedSources, String conversationId, ToolContext ctx) {
        ConversationImportTool importTool = new ConversationImportTool();
        List<String> sources = resolveImportSources(requestedSources);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true);
        ArrayNode perSource = out.putArray("perSource");
        int totalImported = 0;
        int totalSkipped = 0;
        int totalFailed = 0;

        for (String src : sources) {
            ObjectNode req = MAPPER.createObjectNode();
            if (conversationId != null && !conversationId.isBlank() && sources.size() == 1) {
                req.put("action", "import").put("source", src).put("conversation_id", conversationId);
            } else {
                req.put("action", "import-all").put("source", src);
            }
            try {
                ToolResult res = importTool.execute(req, ctx);
                ObjectNode entry = perSource.addObject().put("source", src).put("ok", !res.isError());
                if (res.getMetadata() != null) {
                    int imp = asInt(res.getMetadata().get("imported"));
                    int skip = asInt(res.getMetadata().get("skipped"));
                    int fail = asInt(res.getMetadata().get("failed"));
                    totalImported += imp;
                    totalSkipped += skip;
                    totalFailed += fail;
                    entry.put("imported", imp).put("skipped", skip).put("failed", fail);
                }
                if (res.isError()) {
                    entry.put("error", res.getOutput());
                }
            } catch (Exception e) {
                totalFailed++;
                perSource.addObject().put("source", src).put("ok", false)
                        .put("error", e.getMessage() != null ? e.getMessage() : e.toString());
            }
        }
        out.put("sourcesProcessed", sources.size());
        out.put("totalImported", totalImported);
        out.put("totalSkipped", totalSkipped);
        out.put("totalFailed", totalFailed);
        return out;
    }

    /**
     * Connects to a TLS peer (pairing it if new or reusing an identical existing registration),
     * verifies live reachability/capabilities, and optionally pulls starter state.
     */
    public ObjectNode connectPeer(String peerName,
                                  String address,
                                  String fingerprint,
                                  Path tokenFile,
                                  boolean syncStarterState,
                                  List<String> syncComponents,
                                  boolean confirmed) throws Exception {
        if (!confirmed) {
            throw new IllegalArgumentException("Explicit operator authorization required: confirmed=true / --yes.");
        }
        SyncPeerStore store = new SyncPeerStore(home);
        PeerService peerService = new PeerService(home, workDir, coordination);
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("peer", peerName);

        Optional<ObjectNode> existing = store.loadPeer(peerName);
        if (existing.isPresent()) {
            ObjectNode prev = existing.get();
            if (address != null && !address.isBlank()
                    && (!address.equals(prev.path("address").asText())
                        || (fingerprint != null && !fingerprint.equalsIgnoreCase(prev.path("fingerprint").asText())))) {
                throw new IOException("Peer '" + peerName + "' already exists with a different address or fingerprint. "
                        + "Remove it explicitly before re-pairing.");
            }
            out.put("paired", "existing");
            out.put("address", prev.path("address").asText());
        } else {
            if (address == null || address.isBlank() || fingerprint == null || fingerprint.isBlank() || tokenFile == null) {
                throw new IllegalArgumentException("New peer requires address, fingerprint, and tokenFile.");
            }
            ObjectNode addReq = MAPPER.createObjectNode()
                    .put("action", "add")
                    .put("peer", peerName)
                    .put("address", address)
                    .put("fingerprint", fingerprint)
                    .put("tokenFile", tokenFile.toAbsolutePath().normalize().toString())
                    .put("confirmed", true);
            peerService.execute(addReq);
            out.put("paired", "added");
            out.put("address", address);
        }

        // Verify live reachability & capabilities over pinned TLS.
        ObjectNode status = peerService.execute(
                MAPPER.createObjectNode().put("action", "status").put("peer", peerName));
        out.set("status", status);

        if (syncStarterState) {
            List<String> families = (syncComponents == null || syncComponents.isEmpty())
                    ? STARTER_SYNC_COMPONENTS
                    : SyncCatalog.validate(syncComponents);
            // Intersect with what the remote peer actually exposes so starter pull never fails on optional families.
            Set<String> remoteExposed = new LinkedHashSet<>();
            status.path("components").forEach(n -> remoteExposed.add(n.asText()));
            List<String> pullFamilies = families.stream().filter(remoteExposed::contains).toList();
            if (!pullFamilies.isEmpty()) {
                ObjectNode syncReq = MAPPER.createObjectNode()
                        .put("action", "sync")
                        .put("peer", peerName)
                        .put("direction", "pull")
                        .put("conflict", "remote")
                        .put("dryRun", false)
                        .put("confirmed", true);
                ArrayNode arr = syncReq.putArray("components");
                pullFamilies.forEach(arr::add);
                ObjectNode syncRes = peerService.execute(syncReq);
                out.set("starterSync", syncRes);
            } else {
                out.put("starterSyncSkipped", "Peer exposes none of the requested starter components.");
            }
        }
        return out;
    }

    /**
     * One-shot auto-configuration from a minimal install. Defaults to {@code dryRun=true};
     * executing mutations requires {@code dryRun=false} and {@code confirmed=true}.
     */
    public ObjectNode autoConfigure(JsonNode options, ToolContext toolContext, Consumer<String> progressOut) throws Exception {
        boolean dryRun = options == null || options.path("dryRun").asBoolean(true);
        boolean confirmed = options != null && options.path("confirmed").asBoolean(false);
        if (!dryRun && !confirmed) {
            throw new IllegalArgumentException("Explicit operator authorization required: dryRun=false requires confirmed=true.");
        }
        Consumer<String> log = progressOut != null ? progressOut : ignored -> { };

        ObjectNode result = MAPPER.createObjectNode()
                .put("ok", true)
                .put("dryRun", dryRun);
        ArrayNode steps = result.putArray("steps");

        // Step 1: Ensure ~/.kompile and default configs.
        boolean needsHomeInit = !Files.isDirectory(home) || !Files.isDirectory(home.resolve("config"));
        if (needsHomeInit) {
            if (dryRun) {
                steps.addObject().put("step", "init_home").put("action", "plan")
                        .put("detail", "Create Kompile home and default configs at " + home);
            } else {
                Files.createDirectories(home.resolve("config"));
                Files.createDirectories(home.resolve("conversations"));
                Files.createDirectories(home.resolve("memory"));
                Files.createDirectories(home.resolve("skills"));
                Files.createDirectories(home.resolve("roles"));
                if (home.equals(KompileHome.homeDirectory().toPath().toAbsolutePath().normalize())) {
                    GlobalBootstrap.ensureHomeDirectory();
                    GlobalBootstrap.ensureConfigs();
                }
                log.accept("Initialized Kompile home at " + home);
                steps.addObject().put("step", "init_home").put("action", "applied").put("path", home.toString());
            }
        } else {
            steps.addObject().put("step", "init_home").put("action", "noop").put("detail", "Already initialized");
        }

        // Step 2: Initialize local TLS peer identity so this box can pair/listen immediately.
        boolean initPeerIdentity = options == null || options.path("initPeerIdentity").asBoolean(true);
        Path peerIdDir = home.resolve("peer").resolve("identity");
        boolean hasIdentity = Files.isRegularFile(peerIdDir.resolve("identity.p12"))
                && Files.isRegularFile(peerIdDir.resolve("password"));
        if (initPeerIdentity && !hasIdentity) {
            if (dryRun) {
                steps.addObject().put("step", "init_peer_identity").put("action", "plan")
                        .put("detail", "Generate pinned TLS peer identity at " + peerIdDir);
            } else {
                try {
                    PeerTls.init(peerIdDir);
                    String fp = PeerTls.fingerprint(peerIdDir.resolve("identity.p12"), peerIdDir.resolve("password"));
                    log.accept("Initialized TLS peer identity (fingerprint=" + fp.substring(0, 16) + "…)");
                    steps.addObject().put("step", "init_peer_identity").put("action", "applied")
                            .put("fingerprint", fp);
                } catch (Exception e) {
                    steps.addObject().put("step", "init_peer_identity").put("action", "skipped")
                            .put("reason", e.getMessage() != null ? e.getMessage() : "keytool unavailable");
                }
            }
        } else {
            steps.addObject().put("step", "init_peer_identity").put("action", "noop")
                    .put("detail", hasIdentity ? "Already initialized" : "Skipped by option");
        }

        // Step 3: Optionally download/install requested harnesses.
        List<String> toInstall = stringList(options, "installHarnesses");
        for (String harnessName : toInstall) {
            if (dryRun) {
                Optional<AgentProvider> provider = HarnessInstaller.find(harnessName);
                String installed = provider.map(HarnessOnboardingService::detectBinary).orElse(null);
                steps.addObject().put("step", "install_harness").put("harness", harnessName)
                        .put("action", installed != null ? "noop" : "plan")
                        .put("detail", installed != null ? "Already installed at " + installed : "Download via official vendor installer");
            } else {
                ObjectNode installRes = installHarness(harnessName, false, log);
                installRes.put("step", "install_harness");
                steps.add(installRes);
            }
        }

        // Step 4: Configure starter chat-config.json from best detected (or preferred) harness.
        String preferredHarness = options != null ? options.path("preferredHarness").asText("").trim() : "";
        boolean overwriteChat = options != null && options.path("overwriteChatConfig").asBoolean(false);
        String chosenHarness = pickHarness(preferredHarness);
        boolean chatExists = Files.isRegularFile(home.resolve("chat-config.json"))
                || Files.isRegularFile(home.resolve("config").resolve("chat-config.json"));
        if (chosenHarness != null && (!chatExists || overwriteChat)) {
            if (dryRun) {
                steps.addObject().put("step", "configure_chat").put("action", "plan")
                        .put("harness", chosenHarness)
                        .put("detail", "Write starter passthrough chat config for '" + chosenHarness + "'");
            } else {
                ChatConfig cfg = ChatConfig.loadGlobal();
                if (cfg == null) {
                    cfg = new ChatConfig();
                }
                cfg.setChatMode("passthrough");
                cfg.setPassthroughAgent(chosenHarness);
                cfg.saveGlobal();
                log.accept("Configured default chat harness: " + chosenHarness);
                steps.addObject().put("step", "configure_chat").put("action", "applied")
                        .put("harness", chosenHarness);
            }
        } else {
            steps.addObject().put("step", "configure_chat").put("action", "noop")
                    .put("detail", chatExists ? "Existing chat config preserved" : "No installed harness detected");
        }

        // Step 4b: Optionally configure subagents, harness/judge, auto-compact, process limits, and enforcer.
        KompileExplainService explainer = new KompileExplainService(home, workDir, coordination);
        if (options != null && (options.path("configureSubagents").asBoolean(false)
                || (options.hasNonNull("subagents") && options.path("subagents").isObject()))) {
            ObjectNode subSettings = options.hasNonNull("subagents") && options.path("subagents").isObject()
                    ? ((ObjectNode) options.path("subagents")).deepCopy()
                    : MAPPER.createObjectNode();
            if (options.path("configureSubagents").asBoolean(false) && !subSettings.has("applyRecommendedDefaults")) {
                subSettings.put("applyRecommendedDefaults", true);
            }
            ObjectNode subRes = explainer.configureSection("subagents", subSettings, dryRun, confirmed);
            subRes.put("step", "configure_subagents").put("action", dryRun ? "plan" : "applied");
            steps.add(subRes);
            if (!dryRun) {
                log.accept("Configured subagents: " + subRes.path("changes"));
            }
        }
        applyOptionalSubsystem(options, "harness", "harness", explainer, dryRun, confirmed, steps, log);
        applyOptionalSubsystem(options, "autoCompact", "auto_compact", explainer, dryRun, confirmed, steps, log);
        applyOptionalSubsystem(options, "processLimits", "process_limits", explainer, dryRun, confirmed, steps, log);
        applyOptionalSubsystem(options, "enforcer", "enforcer", explainer, dryRun, confirmed, steps, log);

        // Step 5: Optionally import detected conversations.
        boolean doImport = options != null && options.path("importConversations").asBoolean(false);
        if (doImport) {
            List<String> importSources = stringList(options, "importSources");
            if (dryRun) {
                List<String> resolved = resolveImportSources(importSources);
                steps.addObject().put("step", "import_conversations").put("action", "plan")
                        .set("sources", MAPPER.valueToTree(resolved));
            } else {
                ObjectNode impRes = importConversations(importSources, null, toolContext);
                impRes.put("step", "import_conversations");
                steps.add(impRes);
            }
        }

        // Step 6: Optionally connect & pair a TLS peer.
        if (options != null && options.hasNonNull("peer") && options.path("peer").isObject()) {
            JsonNode peerObj = options.path("peer");
            String pName = peerObj.path("name").asText("").trim();
            String pAddr = peerObj.path("address").asText("").trim();
            String pFp = peerObj.path("fingerprint").asText("").trim();
            String pTok = peerObj.path("tokenFile").asText("").trim();
            boolean syncStarter = peerObj.path("syncStarterState").asBoolean(false);
            List<String> syncComps = stringList(peerObj, "syncComponents");
            if (dryRun) {
                steps.addObject().put("step", "connect_peer").put("action", "plan")
                        .put("peer", pName).put("address", pAddr).put("syncStarterState", syncStarter);
            } else {
                ObjectNode peerRes = connectPeer(pName, pAddr, pFp,
                        pTok.isEmpty() ? null : Path.of(pTok), syncStarter, syncComps, true);
                peerRes.put("step", "connect_peer");
                steps.add(peerRes);
            }
        }

        // Step 7: Optionally auto-attach discovered peers, blob stores & external harnesses as unified sources.
        if (options != null && options.path("autoAttachSources").asBoolean(false)) {
            ObjectNode attachRes = new HarnessSourceService(home, workDir).autoAttach(dryRun, confirmed);
            attachRes.put("step", "auto_attach_sources").put("action", dryRun ? "plan" : "applied");
            steps.add(attachRes);
            if (!dryRun) {
                log.accept("Auto-attached " + attachRes.path("attachedCount").asInt(0) + " harness source(s)");
            }
        }

        result.set("state", inspect(!dryRun));
        return result;
    }

    private static void applyOptionalSubsystem(JsonNode options, String optionField, String section,
                                               KompileExplainService explainer, boolean dryRun, boolean confirmed,
                                               ArrayNode steps, Consumer<String> log) throws IOException {
        if (options == null || !options.hasNonNull(optionField) || !options.path(optionField).isObject()) {
            return;
        }
        ObjectNode res = explainer.configureSection(section, options.path(optionField), dryRun, confirmed);
        res.put("step", "configure_" + section).put("action", dryRun ? "plan" : "applied");
        steps.add(res);
        if (!dryRun) {
            log.accept("Configured " + section + ": " + res.path("changes"));
        }
    }

    public static String detectBinary(AgentProvider agent) {
        if (agent == null || agent.getCommand() == null || agent.getCommand().isBlank()) {
            return null;
        }
        String inInstallDir = HarnessInstaller.findInInstallDirs(agent);
        return inInstallDir != null ? inInstallDir : SubprocessAgentRunner.resolveAgentBinary(agent.getCommand());
    }

    private String pickHarness(String preferred) {
        List<AgentProvider> all = CliAgentRegistry.loadAll();
        if (preferred != null && !preferred.isBlank()) {
            for (AgentProvider p : all) {
                if ((preferred.equalsIgnoreCase(p.getCommand()) || preferred.equalsIgnoreCase(p.getName()))
                        && detectBinary(p) != null) {
                    return p.getCommand();
                }
            }
        }
        for (String order : ChatConfig.getPassthroughAgentOrder()) {
            for (AgentProvider p : all) {
                if (order.equalsIgnoreCase(p.getCommand()) && detectBinary(p) != null) {
                    return p.getCommand();
                }
            }
        }
        for (AgentProvider p : all) {
            if (detectBinary(p) != null) {
                return p.getCommand();
            }
        }
        return null;
    }

    private List<String> resolveImportSources(List<String> requestedSources) {
        boolean allRequested = requestedSources == null || requestedSources.isEmpty()
                || requestedSources.stream().anyMatch(s -> "all".equalsIgnoreCase(s));
        if (!allRequested) {
            return requestedSources;
        }
        List<String> available = new ArrayList<>();
        AggregateChatSourceService aggregate = new AggregateChatSourceService();
        for (SourceInfo info : aggregate.discoverAll()) {
            if (!"kompile".equalsIgnoreCase(info.source()) && info.available() && info.sessionCount() > 0) {
                available.add(info.source());
            }
        }
        return available;
    }

    private static List<String> stringList(JsonNode parent, String field) {
        if (parent == null || !parent.hasNonNull(field)) {
            return List.of();
        }
        JsonNode node = parent.path(field);
        List<String> out = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(n -> {
                String v = n.asText("").trim();
                if (!v.isEmpty()) out.add(v);
            });
        } else if (node.isTextual() && !node.asText().isBlank()) {
            for (String part : node.asText().split("[,\\s]+")) {
                if (!part.isBlank()) out.add(part.trim());
            }
        }
        return out;
    }

    private static int asInt(Object o) {
        return (o instanceof Number n) ? n.intValue() : 0;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
