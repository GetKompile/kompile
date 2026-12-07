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
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.Info;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.SessionModelLadder.ModelRung;
import ai.kompile.cli.main.chat.agent.SubagentToolPreload;
import ai.kompile.cli.main.chat.agent.SubprocessAgentRunner;
import ai.kompile.cli.main.chat.agent.WorkerAgentsMd;
import ai.kompile.cli.main.chat.agent.WorkerVendorPrompt;
import ai.kompile.cli.main.chat.config.AutoCompactSettings;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatUiConfig;
import ai.kompile.cli.main.chat.config.SubagentConfig;
import ai.kompile.cli.main.chat.config.SubagentHarnessConfig;
import ai.kompile.cli.main.chat.config.SubagentRoutes;
import ai.kompile.cli.main.chat.enforcer.EnforcerConfig;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.mcp.McpConfigStore;
import ai.kompile.cli.main.chat.tools.ProcessLimitsConfig;
import ai.kompile.cli.main.codeindex.LocalCodeIndexer;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.extensions.InstalledCliExtensions;
import ai.kompile.cli.main.lsp.LspServerConfig;
import ai.kompile.cli.main.lsp.LspServerRegistry;
import ai.kompile.cli.main.sources.HarnessSourceService;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.PeerTls;
import ai.kompile.cli.main.sync.SyncPeerStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Unified explainer and multi-subsystem configurator for Kompile CLI.
 *
 * <p>Gives both humans ({@code kompile explain}, {@code /explain}) and agents
 * ({@code onboarding action=explain|configure}) a single zero-secret overview of
 * everything installed and configured — including subagent routes/budgets/concurrency,
 * chat &amp; auto-compact, performance harness/judge &amp; edit coordination, process
 * limits, project enforcer, credentials (names only), MCP servers, LSP servers,
 * harnesses, and peer federation.</p>
 */
public final class KompileExplainService {

    public static final Set<String> EXPLAIN_SECTIONS = Set.of(
            "all", "install", "harnesses", "auth", "subagents", "chat",
            "harness", "processes", "enforcer", "mcp", "lsp", "federation", "sources", "commands");

    public static final Set<String> CONFIGURABLE_SECTIONS = Set.of(
            "subagents", "harness", "auto_compact", "process_limits", "chat", "enforcer");

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String RESET = "\033[0m";
    private static final String BOLD = "\033[1m";
    private static final String DIM = "\033[2m";
    private static final String CYAN = "\033[36m";
    private static final String GREEN = "\033[32m";
    private static final String YELLOW = "\033[33m";

    private final Path home;
    private final Path workDir;
    private final CoordinationStateManager coordination;

    public KompileExplainService(Path home, Path workDir, CoordinationStateManager coordination) {
        this.home = (home == null ? KompileHome.homeDirectory().toPath() : home).toAbsolutePath().normalize();
        this.workDir = (workDir == null ? Path.of(System.getProperty("user.dir")) : workDir).toAbsolutePath().normalize();
        this.coordination = coordination;
    }

    /** Produces a complete (or section-scoped) zero-secret explanation of what is installed and configured. */
    public ObjectNode explain(String section, boolean probePeers) throws IOException {
        String wanted = (section == null || section.isBlank()) ? "all" : section.trim().toLowerCase(Locale.ROOT);
        if (!EXPLAIN_SECTIONS.contains(wanted)) {
            throw new IllegalArgumentException("Unknown explain section: " + section
                    + " (expected: " + String.join(", ", EXPLAIN_SECTIONS) + ")");
        }
        boolean all = "all".equals(wanted);
        ObjectNode report = MAPPER.createObjectNode()
                .put("ok", true)
                .put("section", wanted);

        List<String> recommendations = new ArrayList<>();
        HarnessOnboardingService onboarding = new HarnessOnboardingService(home, workDir, coordination);

        if (all || "install".equals(wanted)) {
            report.set("install", buildInstallSection(recommendations));
        }
        if (all || "harnesses".equals(wanted)) {
            report.set("harnesses", buildHarnessesSection(onboarding, recommendations));
        }
        if (all || "auth".equals(wanted)) {
            report.set("auth", buildAuthSection(recommendations));
        }
        if (all || "subagents".equals(wanted)) {
            report.set("subagents", buildSubagentsSection(recommendations));
        }
        if (all || "chat".equals(wanted)) {
            report.set("chat", buildChatSection(recommendations));
        }
        if (all || "harness".equals(wanted)) {
            report.set("harness", buildHarnessSection());
        }
        if (all || "processes".equals(wanted)) {
            report.set("processes", buildProcessesSection(recommendations));
        }
        if (all || "enforcer".equals(wanted)) {
            report.set("enforcer", buildEnforcerSection(recommendations));
        }
        if (all || "mcp".equals(wanted)) {
            report.set("mcp", buildMcpAndAssetsSection());
        }
        if (all || "lsp".equals(wanted)) {
            report.set("lsp", buildLspSection());
        }
        if (all || "federation".equals(wanted)) {
            report.set("federation", buildFederationSection(probePeers, recommendations));
        }
        if (all || "sources".equals(wanted)) {
            report.set("sources", buildSourcesSection(recommendations));
        }
        if (all || "commands".equals(wanted)) {
            report.set("quickCommands", buildQuickCommands());
        }

        ArrayNode recArr = report.putArray("recommendations");
        recommendations.forEach(recArr::add);
        return report;
    }

    /** Configures one subsystem cleanly (dry-run by default; requires dryRun=false && confirmed=true to write). */
    public ObjectNode configureSection(String section, JsonNode settings, boolean dryRun, boolean confirmed) throws IOException {
        if (section == null || section.isBlank()) {
            throw new IllegalArgumentException("section is required (expected: " + String.join(", ", CONFIGURABLE_SECTIONS) + ")");
        }
        String key = section.trim().toLowerCase(Locale.ROOT);
        if (!CONFIGURABLE_SECTIONS.contains(key)) {
            throw new IllegalArgumentException("Unknown configuration section '" + section
                    + "' (expected: " + String.join(", ", CONFIGURABLE_SECTIONS) + ")");
        }
        if (!dryRun && !confirmed) {
            throw new IllegalArgumentException("Explicit operator authorization required: dryRun=false requires confirmed=true.");
        }
        if (settings == null || !settings.isObject()) {
            throw new IllegalArgumentException("settings object is required for action=configure.");
        }

        return switch (key) {
            case "subagents" -> configureSubagents(settings, dryRun);
            case "harness" -> configureHarness(settings, dryRun);
            case "auto_compact" -> configureAutoCompact(settings, dryRun);
            case "process_limits" -> configureProcessLimits(settings, dryRun);
            case "chat" -> configureChat(settings, dryRun);
            case "enforcer" -> configureEnforcer(settings, dryRun);
            default -> throw new IllegalArgumentException("Unsupported section: " + section);
        };
    }

    private ObjectNode buildInstallSection(List<String> recommendations) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("cliVersion", Info.getVersion());
        node.put("kompileHome", home.toString());
        node.put("workingDirectory", workDir.toString());
        node.put("javaVersion", System.getProperty("java.version", "unknown"));
        boolean homeReady = Files.isDirectory(home) && Files.isDirectory(home.resolve("config"));
        node.put("homeInitialized", homeReady);
        node.put("localRuntimeInstalled", InstalledCliExtensions.isLocalRuntimePresent());

        Path distInfo = home.resolve(".dist-info.json");
        if (!Files.isRegularFile(distInfo)) {
            distInfo = KompileHome.installDirectory().toPath().resolve(".dist-info.json");
        }
        if (Files.isRegularFile(distInfo)) {
            try {
                JsonNode d = MAPPER.readTree(distInfo.toFile());
                node.put("variant", d.path("variant").asText("unknown"));
                node.put("platform", d.path("platform").asText("unknown"));
                node.put("backendProfile", d.path("backendProfile").asText("cpu"));
            } catch (IOException ignored) { }
        }
        if (!homeReady) {
            recommendations.add("Initialize Kompile home: `kompile onboard --auto --yes` or `onboarding(action='auto_configure')`.");
        }
        return node;
    }

    private ObjectNode buildHarnessesSection(HarnessOnboardingService onboarding, List<String> recommendations) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode harnesses = onboarding.detectHarnessesArray();
        node.set("cliHarnesses", harnesses);
        List<String> installed = new ArrayList<>();
        for (JsonNode h : harnesses) {
            if (h.path("installed").asBoolean(false)) installed.add(h.path("command").asText());
        }
        node.put("installedCount", installed.size());

        ArrayNode convSources = onboarding.detectConversationSourcesArray();
        node.set("conversationSources", convSources);
        int importable = 0;
        for (JsonNode s : convSources) {
            if (s.path("available").asBoolean(false)) importable += s.path("sessionCount").asInt(0);
        }
        node.put("importableConversations", importable);
        if (installed.isEmpty()) {
            recommendations.add("Download an agent harness CLI: `kompile onboard` or `harness_manager(action='install', harness='claude', confirmed=true)`.");
        }
        if (importable > 0) {
            recommendations.add("Import " + importable + " external harness conversation(s): `kompile onboard --auto --import-all --yes` or `conversation_import(action='import-all', source='all')`.");
        }
        return node;
    }

    private ObjectNode buildAuthSection(List<String> recommendations) {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode creds = node.putArray("storedCredentials");
        try {
            CredentialStore store = new CredentialStore(home.resolve(CredentialStore.AUTH_FILE));
            for (CredentialStore.CredentialInfo info : store.list()) {
                ObjectNode c = creds.addObject();
                c.put("provider", info.providerId());
                c.put("name", info.credentialName());
                c.put("type", info.type());
                c.put("active", info.active());
                String st = info.status();
                if (!st.isBlank()) c.put("status", st);
            }
        } catch (Exception e) {
            node.put("note", "Could not inspect credential store: " + e.getMessage());
        }
        node.put("count", creds.size());
        if (creds.isEmpty()) {
            recommendations.add("Sign in to a provider (or use a vendor CLI harness): `kompile auth login`.");
        }
        return node;
    }

    private ObjectNode buildSubagentsSection(List<String> recommendations) {
        Path cfgPath = home.resolve("config").resolve("subagent-config.json");
        ObjectNode node = MAPPER.createObjectNode();
        node.put("configFile", cfgPath.toString());
        node.put("exists", Files.isRegularFile(cfgPath));

        try {
            SubagentConfig policy = SubagentConfig.load(cfgPath);
            SubagentHarnessConfig harness = SubagentHarnessConfig.load(cfgPath);
            SubagentRoutes routes = SubagentRoutes.load(cfgPath);
            List<String> preloadTools = SubagentToolPreload.configuredDefault(cfgPath);

            node.put("maxConcurrent", policy.maxConcurrent());
            node.put("maxConcurrentPerSession", policy.maxConcurrentPerSession());
            node.set("bannedModels", MAPPER.valueToTree(policy.bannedModels()));
            node.put("failoverEnabled", policy.failoverEnabled());
            ArrayNode rungs = node.putArray("failoverRungs");
            for (ModelRung r : policy.failoverRungs()) {
                rungs.add(rungToJson(r));
            }

            ObjectNode budgets = node.putObject("budgets");
            budgets.put("defaultTokenBudget", harness.defaultTokenBudget());
            budgets.put("defaultSessionTokenBudget", harness.defaultSessionTokenBudget());
            budgets.put("defaultWallClockMinutes", harness.defaultWallClockMinutes());
            budgets.put("defaultCostBudgetUsd", harness.defaultCostBudgetUsd());
            budgets.put("defaultContextCeilingTok", harness.defaultContextCeilingTok());
            budgets.put("workerAutoResume", harness.workerAutoResume());
            budgets.put("workerResumeGraceSeconds", harness.workerResumeGraceSeconds());

            ObjectNode routesNode = node.putObject("routes");
            if (routes.defaultRoute() != null) {
                routesNode.set("default", rungToJson(routes.defaultRoute()));
            } else {
                routesNode.putNull("default");
            }
            ObjectNode roleRoutes = routesNode.putObject("roles");
            routes.roleRoutes().forEach((role, r) -> roleRoutes.set(role, rungToJson(r)));

            node.set("defaultPreloadTools", MAPPER.valueToTree(preloadTools));

            if (routes.defaultRoute() == null && routes.roleRoutes().isEmpty()) {
                recommendations.add("Configure subagent routing/credentials (subagents never borrow the parent's login): "
                        + "`/subagent-config route ...` or `onboarding(action='configure', section='subagents', ...)`.");
            }
            if (policy.maxConcurrent() < 0 && policy.maxConcurrentPerSession() < 0) {
                recommendations.add("Set subagent concurrency caps (currently unlimited) to prevent fan-out quota spikes: "
                        + "`/subagent-config max 4` / `onboarding(action='configure', section='subagents', settings={maxConcurrent:4, maxConcurrentPerSession:3})`.");
            }
        } catch (IOException e) {
            node.put("error", e.getMessage());
        }
        return node;
    }

    private ObjectNode buildChatSection(List<String> recommendations) {
        ObjectNode node = MAPPER.createObjectNode();
        Path globalChat = home.resolve("chat-config.json");
        boolean exists = Files.isRegularFile(globalChat);
        node.put("configFile", globalChat.toString());
        node.put("exists", exists);
        ChatConfig cfg = ChatConfig.loadGlobal();
        if (cfg != null) {
            node.put("chatMode", cfg.getChatMode() != null ? cfg.getChatMode() : "standard");
            if (cfg.getPassthroughAgent() != null) node.put("passthroughAgent", cfg.getPassthroughAgent());
            if (cfg.getProvider() != null) node.put("provider", cfg.getProvider());
            if (cfg.getModel() != null) node.put("model", cfg.getModel());
            ObjectNode compact = node.putObject("autoCompact");
            compact.put("enabled", cfg.isAutoCompactEnabled());
            compact.put("threshold", cfg.getAutoCompactThreshold());
            compact.put("reserveTokens", cfg.getCompactionReserveTokens());
            compact.put("contextWindowTokens", cfg.getContextWindowTokens());
            compact.put("maxOutputTokens", cfg.getMaxOutputTokens());
        } else {
            recommendations.add("Configure default chat harness/provider: `kompile onboard --auto --yes` or `kompile configure chat`.");
        }
        ChatUiConfig ui = ChatUiConfig.loadEffective(workDir, null);
        node.put("uiPreset", ui.getPreset());
        return node;
    }

    private ObjectNode buildHarnessSection() {
        ObjectNode node = MAPPER.createObjectNode();
        Path cfgFile = HarnessConfig.getConfigFilePath();
        node.put("configFile", cfgFile.toString());
        node.put("exists", Files.isRegularFile(cfgFile));
        HarnessConfig hc = HarnessConfig.load(MAPPER);
        node.put("enabled", hc.isEnabled());
        node.put("judgeGlobalEnabled", hc.isJudgeGlobalEnabled());
        node.put("judgeEnabled", hc.isJudgeEnabled());
        node.put("judgeMode", hc.getJudgeMode() != null ? hc.getJudgeMode() : "auto");
        if (hc.getJudgeProvider() != null) node.put("judgeProvider", hc.getJudgeProvider());
        if (hc.getJudgeModel() != null) node.put("judgeModel", hc.getJudgeModel());
        node.put("judgeEffort", hc.getJudgeEffort() != null ? hc.getJudgeEffort() : "");
        node.put("autoSwapEnabled", hc.isAutoSwapEnabled());
        node.put("rateLimitFallbackEnabled", hc.isRateLimitFallbackEnabled());
        node.put("editCoordinationMode", hc.getEditCoordinationMode());
        node.put("editLockLeaseSeconds", hc.getEditLockLeaseSeconds());
        return node;
    }

    private ObjectNode buildProcessesSection(List<String> recommendations) {
        ObjectNode node = MAPPER.createObjectNode();
        Path file = home.resolve("process-limits.json");
        node.put("configFile", file.toString());
        node.put("exists", Files.isRegularFile(file));
        try {
            ProcessLimitsConfig.Limits limits = ProcessLimitsConfig.loadForHome(home);
            node.put("enabled", limits.enabled());
            node.put("maxRuntimeMinutes", limits.maxRuntimeMinutes());
            node.put("testTimeoutMinutes", limits.testTimeoutMinutes());
            if (limits.idleTimeoutMinutes() != null) node.put("idleTimeoutMinutes", limits.idleTimeoutMinutes());
            else node.putNull("idleTimeoutMinutes");
            node.put("maxConcurrent", limits.maxConcurrent());
            node.put("testPatternsCount", limits.testPatterns().size());
            node.put("excludePatternsCount", limits.excludePatterns().size());
            if (!Files.isRegularFile(file)) {
                recommendations.add("Optional: set global background process/test timeouts to catch hung runs: "
                        + "`/process-config global set testTimeoutMinutes 30` or `onboarding(action='configure', section='process_limits', ...)`.");
            }
        } catch (IOException e) {
            node.put("error", e.getMessage());
        }
        return node;
    }

    private ObjectNode buildEnforcerSection(List<String> recommendations) {
        ObjectNode node = MAPPER.createObjectNode();
        boolean exists = EnforcerConfig.exists(workDir);
        node.put("exists", exists);
        node.put("projectDir", workDir.toString());
        if (exists) {
            EnforcerConfig ec = EnforcerConfig.load(workDir);
            if (ec != null) {
                node.put("agent", ec.getAgent());
                node.put("archiveDiffs", ec.isArchiveDiffs());
                node.put("autoRollbackOnViolation", ec.isAutoRollbackOnViolation());
                node.put("maxCorrections", ec.getMaxCorrections());
                if (ec.getJudgeMode() != null) node.put("judgeMode", ec.getJudgeMode());
                node.put("judgeFallbackPolicy", ec.getJudgeFallbackPolicy());
            }
        } else if (Files.isDirectory(workDir.resolve(".kompile"))) {
            recommendations.add("Optional: configure project enforcer rules/diff-archiving with `kompile configure enforcer` or `onboarding(action='configure', section='enforcer', ...)`.");
        }
        return node;
    }

    private ObjectNode buildMcpAndAssetsSection() {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode servers = node.putArray("customMcpServers");
        try {
            McpConfigStore store = new McpConfigStore(workDir);
            for (McpConfigStore.ConfiguredServer s : store.list(McpConfigStore.View.EFFECTIVE)) {
                ObjectNode item = servers.addObject();
                item.put("name", s.name());
                item.put("scope", s.scope().name().toLowerCase(Locale.ROOT));
                if (s.config().has("url")) item.put("transport", "http");
                else if (s.config().has("command")) item.put("transport", "stdio");
            }
        } catch (Exception ignored) { }

        ObjectNode assets = node.putObject("workspaceAssets");
        assets.put("globalSkills", countEntries(home.resolve("skills")));
        assets.put("globalRoles", countEntries(home.resolve("roles")));
        assets.put("globalMemories", countMarkdownFiles(home.resolve("memory")));
        assets.put("projectMemories", countMarkdownFiles(workDir.resolve(".kompile").resolve("memory")));
        assets.put("extensions", countEntries(home.resolve("extensions")));
        assets.put("conversations", countFilesWithSuffix(home.resolve("conversations"), ".txt"));
        assets.put("codeIndexPresent", Files.isDirectory(LocalCodeIndexer.getBaseIndexDir()));
        return node;
    }

    private ObjectNode buildLspSection() {
        ObjectNode node = MAPPER.createObjectNode();
        ArrayNode installed = node.putArray("installed");
        ArrayNode missing = node.putArray("missing");
        try {
            LspServerRegistry registry = LspServerRegistry.forHome();
            for (Map.Entry<String, LspServerConfig> entry : registry.servers().entrySet()) {
                LspServerConfig cfg = entry.getValue();
                if (!cfg.enabled()) continue;
                Optional<List<String>> cmd = registry.resolveCommand(cfg);
                if (cmd.isPresent()) {
                    installed.addObject()
                            .put("language", entry.getKey())
                            .put("command", cmd.get().get(0));
                } else {
                    missing.add(entry.getKey());
                }
            }
        } catch (Exception e) {
            node.put("error", e.getMessage());
        }
        node.put("installedCount", installed.size());
        node.put("missingCount", missing.size());
        return node;
    }

    private ObjectNode buildFederationSection(boolean probePeers, List<String> recommendations) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        Path idDir = home.resolve("peer").resolve("identity");
        boolean hasId = Files.isRegularFile(idDir.resolve("identity.p12"))
                && Files.isRegularFile(idDir.resolve("password"));
        node.put("peerIdentityInitialized", hasId);
        if (hasId) {
            try {
                node.put("peerFingerprint", PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password")));
            } catch (Exception ignored) { }
        }
        Optional<ObjectNode> activeListener = PeerService.inspectActiveListener(home);
        node.put("listenerRunning", activeListener.isPresent());
        activeListener.ifPresent(l -> node.set("listener", l));

        SyncPeerStore store = new SyncPeerStore(home);
        ArrayNode peersArr = node.putArray("peers");
        PeerService peerSvc = probePeers ? new PeerService(home, workDir, coordination) : null;
        int tlsCount = 0;
        for (String name : store.listPeers()) {
            Optional<ObjectNode> recOpt = store.loadPeer(name);
            if (recOpt.isEmpty()) continue;
            ObjectNode rec = recOpt.get();
            boolean isTls = rec.hasNonNull("address");
            if (isTls) tlsCount++;
            ObjectNode p = peersArr.addObject()
                    .put("name", name)
                    .put("type", isTls ? "tls" : "ssh")
                    .put("address", isTls ? rec.path("address").asText() : rec.path("ssh").asText(""));
            if (isTls && probePeers && peerSvc != null) {
                try {
                    ObjectNode st = peerSvc.execute(MAPPER.createObjectNode().put("action", "status").put("peer", name));
                    p.put("reachable", st.path("ok").asBoolean(false));
                    p.put("allowSearch", st.path("allowSearch").asBoolean(false));
                    p.put("allowArtifacts", st.path("allowArtifacts").asBoolean(false));
                    if (st.has("searchableComponents")) p.set("searchableComponents", st.path("searchableComponents"));
                } catch (Exception e) {
                    p.put("reachable", false);
                    p.put("error", e.getMessage() != null ? e.getMessage() : "unreachable");
                }
            }
        }
        node.put("tlsPeerCount", tlsCount);

        ArrayNode blobArr = node.putArray("blobStores");
        try {
            BlobStoreConfig bcfg = BlobStoreConfig.load(BlobStoreConfig.configFile(home));
            bcfg.stores.forEach((storeName, entry) -> blobArr.addObject()
                    .put("name", storeName)
                    .put("provider", entry.provider != null ? entry.provider : "")
                    .put("readOnly", entry.readOnly));
        } catch (Exception ignored) { }

        if (!hasId) {
            recommendations.add("Initialize local TLS peer identity for federation: `kompile peer init --yes`.");
        }
        if (tlsCount == 0) {
            recommendations.add("Pair a remote Kompile host for zero-SSH sync & federated search: `kompile onboard` or `kompile peer add ...`.");
        }
        return node;
    }

    private ObjectNode buildSourcesSection(List<String> recommendations) {
        try {
            ObjectNode status = new HarnessSourceService(home, workDir).status();
            int unattached = status.path("discoveredUnattachedCount").asInt(0);
            if (unattached > 0) {
                recommendations.add("Attach " + unattached + " discovered backend(s) (peers/blob stores/external harnesses) as unified sources: "
                        + "`kompile sources auto-attach --yes` or `/sources auto-attach --yes`.");
            }
            return status;
        } catch (Exception e) {
            return MAPPER.createObjectNode().put("ok", false).put("error", e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private ObjectNode buildQuickCommands() {
        ObjectNode q = MAPPER.createObjectNode();
        q.put("guidedWizard", "kompile onboard  (or /onboard in chat)");
        q.put("systemOverview", "kompile explain [section] [--json]  (or /explain in chat, onboarding action=explain)");
        q.put("harnessSources", "kompile sources [status|discover|auto-attach|add|search|pull|push]  (or /sources in chat, sources MCP tool)");
        q.put("fullConfigureMenu", "kompile configure");
        q.put("downloadHarness", "kompile onboard --auto --install claude,codex --yes  (or harness_manager action=install)");
        q.put("importConversations", "kompile onboard --auto --import-all --yes  (or conversation_import action=import-all source=all)");
        q.put("configureSubagents", "/subagent-config  (or onboarding action=configure section=subagents)");
        q.put("serveBootstrapHttp", "kompile peer serve-install --yes");
        q.put("listenForPeers", "kompile peer listen --bind 0.0.0.0 --port 7337 --search-only transcripts --allow-artifacts --yes");
        q.put("federatedSearch", "kompile peer search \"query\"  (or memory/transcript_search with include_peers=true)");
        q.put("processLimits", "/process-config global set testTimeoutMinutes 30  (or onboarding action=configure section=process_limits)");
        q.put("autoCompact", "/auto-compact threshold 80%  (or onboarding action=configure section=auto_compact)");
        return q;
    }

    // ─── Section configurators ──────────────────────────────────────────────

    private ObjectNode configureSubagents(JsonNode settings, boolean dryRun) throws IOException {
        Path cfgPath = home.resolve("config").resolve("subagent-config.json");
        SubagentConfig policy = SubagentConfig.load(cfgPath);
        SubagentHarnessConfig harness = SubagentHarnessConfig.load(cfgPath);
        SubagentRoutes routes = SubagentRoutes.load(cfgPath);

        int maxConcurrent = policy.maxConcurrent();
        int maxPerSession = policy.maxConcurrentPerSession();
        List<String> bans = new ArrayList<>(policy.bannedModels());
        boolean failoverEnabled = policy.failoverEnabled();

        long tokenBudget = harness.defaultTokenBudget();
        long sessionBudget = harness.defaultSessionTokenBudget();
        long wallClock = harness.defaultWallClockMinutes();
        double costBudget = harness.defaultCostBudgetUsd();
        long contextCeiling = harness.defaultContextCeilingTok();
        boolean autoResume = harness.workerAutoResume();
        int resumeGrace = harness.workerResumeGraceSeconds();

        List<String> changes = new ArrayList<>();

        if (settings.path("applyRecommendedDefaults").asBoolean(false)) {
            if (maxConcurrent < 0) { maxConcurrent = 4; changes.add("maxConcurrent=4"); }
            if (maxPerSession < 0) { maxPerSession = 3; changes.add("maxConcurrentPerSession=3"); }
            autoResume = true;
            changes.add("workerAutoResume=true");
            if (routes.defaultRoute() == null) {
                ModelRung autoNative = pickCompliantNativeSubagentRoute();
                if (autoNative != null) {
                    routes = routes.withDefault(autoNative);
                    changes.add("routes.default=" + autoNative.provider() + " (native CLI login)");
                }
            }
        }

        if (settings.has("maxConcurrent")) {
            maxConcurrent = settings.path("maxConcurrent").asInt();
            changes.add("maxConcurrent=" + maxConcurrent);
        }
        if (settings.has("maxConcurrentPerSession")) {
            maxPerSession = settings.path("maxConcurrentPerSession").asInt();
            changes.add("maxConcurrentPerSession=" + maxPerSession);
        }
        if (settings.has("bannedModels") && settings.path("bannedModels").isArray()) {
            bans.clear();
            settings.path("bannedModels").forEach(n -> bans.add(n.asText()));
            changes.add("bannedModels=" + bans);
        }
        if (settings.has("failoverEnabled")) {
            failoverEnabled = settings.path("failoverEnabled").asBoolean();
            changes.add("failoverEnabled=" + failoverEnabled);
        }
        if (settings.has("defaultTokenBudget")) {
            tokenBudget = settings.path("defaultTokenBudget").asLong();
            changes.add("defaultTokenBudget=" + tokenBudget);
        }
        if (settings.has("defaultSessionTokenBudget")) {
            sessionBudget = settings.path("defaultSessionTokenBudget").asLong();
            changes.add("defaultSessionTokenBudget=" + sessionBudget);
        }
        if (settings.has("defaultWallClockMinutes")) {
            wallClock = settings.path("defaultWallClockMinutes").asLong();
            changes.add("defaultWallClockMinutes=" + wallClock);
        }
        if (settings.has("defaultCostBudgetUsd")) {
            costBudget = settings.path("defaultCostBudgetUsd").asDouble();
            changes.add("defaultCostBudgetUsd=" + costBudget);
        }
        if (settings.has("defaultContextCeilingTok")) {
            contextCeiling = settings.path("defaultContextCeilingTok").asLong();
            changes.add("defaultContextCeilingTok=" + contextCeiling);
        }
        if (settings.has("workerAutoResume")) {
            autoResume = settings.path("workerAutoResume").asBoolean();
            changes.add("workerAutoResume=" + autoResume);
        }
        if (settings.has("workerResumeGraceSeconds")) {
            resumeGrace = settings.path("workerResumeGraceSeconds").asInt();
            changes.add("workerResumeGraceSeconds=" + resumeGrace);
        }
        if (settings.has("defaultRoute")) {
            JsonNode dr = settings.get("defaultRoute");
            if (dr == null || dr.isNull()) {
                routes = routes.withDefault(null);
                changes.add("routes.default=cleared");
            } else if (dr.isObject()) {
                ModelRung rung = parseRung(dr);
                routes = routes.withDefault(rung);
                changes.add("routes.default=" + rung.provider() + (rung.model() != null ? "/" + rung.model() : ""));
            }
        }
        if (settings.has("roleRoutes") && settings.path("roleRoutes").isObject()) {
            var fields = settings.path("roleRoutes").fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (e.getValue().isNull()) {
                    routes = routes.withRole(e.getKey(), null);
                    changes.add("routes.roles." + e.getKey() + "=cleared");
                } else if (e.getValue().isObject()) {
                    ModelRung rung = parseRung(e.getValue());
                    routes = routes.withRole(e.getKey(), rung);
                    changes.add("routes.roles." + e.getKey() + "=" + rung.provider());
                }
            }
        }

        List<String> preloadTools = null;
        boolean updatePreload = false;
        if (settings.has("preloadTools")) {
            updatePreload = true;
            if (settings.get("preloadTools").isNull()) {
                preloadTools = null;
                changes.add("preloadTools=default");
            } else if (settings.path("preloadTools").isArray()) {
                List<String> list = new ArrayList<>();
                settings.path("preloadTools").forEach(n -> list.add(n.asText()));
                preloadTools = list;
                changes.add("preloadTools=" + list);
            } else {
                preloadTools = SubagentToolPreload.parse(settings.path("preloadTools").asText());
                changes.add("preloadTools=" + preloadTools);
            }
        }

        Map<String, String> agentsMdUpdates = new LinkedHashMap<>();
        if (settings.has("agentsMd") && settings.path("agentsMd").isObject()) {
            var it = settings.path("agentsMd").fields();
            while (it.hasNext()) {
                var e = it.next();
                String rt = WorkerAgentsMd.parseRuntime(e.getKey());
                String mode = WorkerAgentsMd.parseMode(e.getValue().asText());
                agentsMdUpdates.put(rt, mode);
                changes.add("agentsMd." + rt + "=" + mode);
            }
        }
        Map<String, String> vendorPromptUpdates = new LinkedHashMap<>();
        if (settings.has("vendorPrompt") && settings.path("vendorPrompt").isObject()) {
            var it = settings.path("vendorPrompt").fields();
            while (it.hasNext()) {
                var e = it.next();
                String mode = WorkerVendorPrompt.parseMode(e.getValue().asText());
                vendorPromptUpdates.put(e.getKey(), mode);
                changes.add("vendorPrompt." + e.getKey() + "=" + mode);
            }
        }

        // Validate records before writing (even on dryRun!).
        SubagentConfig nextPolicy = new SubagentConfig(maxConcurrent, maxPerSession, bans, failoverEnabled, policy.failoverRungs());
        SubagentHarnessConfig nextHarness = new SubagentHarnessConfig(
                tokenBudget, contextCeiling, wallClock, autoResume, resumeGrace, sessionBudget, costBudget);

        if (!dryRun) {
            nextPolicy.save(cfgPath);
            nextHarness.save(cfgPath);
            routes.save(cfgPath);
            if (updatePreload) {
                SubagentToolPreload.saveDefault(cfgPath, preloadTools);
            }
            for (var e : agentsMdUpdates.entrySet()) {
                WorkerAgentsMd.save(cfgPath, e.getKey(), e.getValue());
            }
            for (var e : vendorPromptUpdates.entrySet()) {
                WorkerVendorPrompt.save(cfgPath, e.getKey(), e.getValue());
            }
        }

        ObjectNode out = MAPPER.createObjectNode()
                .put("ok", true)
                .put("section", "subagents")
                .put("dryRun", dryRun)
                .put("configFile", cfgPath.toString());
        out.set("changes", MAPPER.valueToTree(changes));
        out.set("current", buildSubagentsSection(new ArrayList<>()));
        return out;
    }

    private ObjectNode configureHarness(JsonNode settings, boolean dryRun) {
        HarnessConfig hc = HarnessConfig.load(MAPPER);
        List<String> changes = new ArrayList<>();
        if (settings.has("enabled")) { hc.setEnabled(settings.path("enabled").asBoolean()); changes.add("enabled=" + hc.isEnabled()); }
        if (settings.has("judgeGlobalEnabled")) { hc.setJudgeGlobalEnabled(settings.path("judgeGlobalEnabled").asBoolean()); changes.add("judgeGlobalEnabled=" + hc.isJudgeGlobalEnabled()); }
        if (settings.has("judgeEnabled")) { hc.setJudgeEnabled(settings.path("judgeEnabled").asBoolean()); changes.add("judgeEnabled=" + hc.isJudgeEnabled()); }
        if (settings.has("judgeMode")) { hc.setJudgeMode(settings.path("judgeMode").asText()); changes.add("judgeMode=" + hc.getJudgeMode()); }
        if (settings.has("judgeProvider")) { hc.setJudgeProvider(settings.path("judgeProvider").asText()); changes.add("judgeProvider=" + hc.getJudgeProvider()); }
        if (settings.has("judgeModel")) { hc.setJudgeModel(settings.path("judgeModel").asText()); changes.add("judgeModel=" + hc.getJudgeModel()); }
        if (settings.has("judgeEffort")) { hc.setJudgeEffort(settings.path("judgeEffort").asText()); changes.add("judgeEffort=" + hc.getJudgeEffort()); }
        if (settings.has("autoSwapEnabled")) { hc.setAutoSwapEnabled(settings.path("autoSwapEnabled").asBoolean()); changes.add("autoSwapEnabled=" + hc.isAutoSwapEnabled()); }
        if (settings.has("rateLimitFallbackEnabled")) { hc.setRateLimitFallbackEnabled(settings.path("rateLimitFallbackEnabled").asBoolean()); changes.add("rateLimitFallbackEnabled=" + hc.isRateLimitFallbackEnabled()); }
        if (settings.has("editCoordinationMode")) {
            String mode = settings.path("editCoordinationMode").asText().trim().toLowerCase(Locale.ROOT);
            if (!Set.of("enforce", "advisory", "off").contains(mode)) {
                throw new IllegalArgumentException("editCoordinationMode must be enforce, advisory, or off");
            }
            hc.setEditCoordinationMode(mode);
            changes.add("editCoordinationMode=" + mode);
        }
        if (settings.has("editLockLeaseSeconds")) {
            int lease = Math.max(60, settings.path("editLockLeaseSeconds").asInt(600));
            hc.setEditLockLeaseSeconds(lease);
            changes.add("editLockLeaseSeconds=" + lease);
        }
        if (!dryRun) {
            hc.save(MAPPER);
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("section", "harness").put("dryRun", dryRun);
        out.set("changes", MAPPER.valueToTree(changes));
        out.set("current", buildHarnessSection());
        return out;
    }

    private ObjectNode configureAutoCompact(JsonNode settings, boolean dryRun) throws IOException {
        ChatConfig cfg = ChatConfig.loadGlobal();
        if (cfg == null) cfg = new ChatConfig();
        List<String> changes = new ArrayList<>();
        if (settings.has("enabled")) {
            cfg.setAutoCompactEnabled(settings.path("enabled").asBoolean());
            changes.add("autoCompactEnabled=" + cfg.isAutoCompactEnabled());
        }
        if (settings.has("threshold")) {
            double t = AutoCompactSettings.parseThreshold(settings.path("threshold").asText());
            cfg.setAutoCompactThreshold(t);
            changes.add("autoCompactThreshold=" + t);
        }
        if (settings.has("reserveTokens")) {
            int v = AutoCompactSettings.parseTokens(settings.path("reserveTokens").asText());
            cfg.setCompactionReserveTokens(v);
            changes.add("compactionReserveTokens=" + v);
        }
        if (settings.has("contextWindowTokens")) {
            int v = AutoCompactSettings.parseTokens(settings.path("contextWindowTokens").asText());
            cfg.setContextWindowTokens(v);
            changes.add("contextWindowTokens=" + v);
        }
        if (settings.has("maxOutputTokens")) {
            int v = AutoCompactSettings.parseTokens(settings.path("maxOutputTokens").asText());
            cfg.setMaxOutputTokens(v);
            changes.add("maxOutputTokens=" + v);
        }
        if (!dryRun) {
            cfg.saveGlobal();
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("section", "auto_compact").put("dryRun", dryRun);
        out.set("changes", MAPPER.valueToTree(changes));
        out.set("current", buildChatSection(new ArrayList<>()));
        return out;
    }

    private ObjectNode configureProcessLimits(JsonNode settings, boolean dryRun) {
        List<String> commands = new ArrayList<>();
        if (settings.has("enabled")) {
            commands.add(settings.path("enabled").asBoolean() ? "global enable" : "global disable");
        }
        if (settings.has("maxRuntimeMinutes")) {
            commands.add("global set maxRuntimeMinutes " + settings.path("maxRuntimeMinutes").asText());
        }
        if (settings.has("testTimeoutMinutes")) {
            commands.add("global set testTimeoutMinutes " + settings.path("testTimeoutMinutes").asText());
        }
        if (settings.has("idleTimeoutMinutes")) {
            commands.add("global set idleTimeoutMinutes " + settings.path("idleTimeoutMinutes").asText());
        }
        if (settings.has("maxConcurrent")) {
            commands.add("global set maxConcurrent " + settings.path("maxConcurrent").asText());
        }
        List<String> applied = new ArrayList<>();
        if (!dryRun) {
            for (String cmd : commands) {
                applied.add(ProcessLimitsConfig.commandForHome(cmd, home));
            }
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("section", "process_limits").put("dryRun", dryRun);
        out.set("changes", MAPPER.valueToTree(dryRun ? commands : applied));
        out.set("current", buildProcessesSection(new ArrayList<>()));
        return out;
    }

    private ObjectNode configureChat(JsonNode settings, boolean dryRun) throws IOException {
        ChatConfig cfg = ChatConfig.loadGlobal();
        if (cfg == null) cfg = new ChatConfig();
        List<String> changes = new ArrayList<>();
        if (settings.has("chatMode")) {
            String mode = settings.path("chatMode").asText().trim().toLowerCase(Locale.ROOT);
            if (!Set.of("standard", "passthrough").contains(mode)) {
                throw new IllegalArgumentException("chatMode must be standard or passthrough");
            }
            cfg.setChatMode(mode);
            changes.add("chatMode=" + mode);
        }
        if (settings.has("passthroughAgent")) {
            cfg.setPassthroughAgent(settings.path("passthroughAgent").asText().trim());
            changes.add("passthroughAgent=" + cfg.getPassthroughAgent());
        }
        if (settings.has("provider")) {
            cfg.setProvider(settings.path("provider").asText().trim());
            changes.add("provider=" + cfg.getProvider());
        }
        if (settings.has("model")) {
            cfg.setModel(settings.path("model").asText().trim());
            changes.add("model=" + cfg.getModel());
        }
        if (!dryRun) {
            cfg.saveGlobal();
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("section", "chat").put("dryRun", dryRun);
        out.set("changes", MAPPER.valueToTree(changes));
        out.set("current", buildChatSection(new ArrayList<>()));
        return out;
    }

    private ObjectNode configureEnforcer(JsonNode settings, boolean dryRun) throws IOException {
        EnforcerConfig ec = EnforcerConfig.exists(workDir) ? EnforcerConfig.load(workDir) : new EnforcerConfig();
        if (ec == null) ec = new EnforcerConfig();
        List<String> changes = new ArrayList<>();
        if (settings.has("agent")) { ec.setAgent(settings.path("agent").asText()); changes.add("agent=" + ec.getAgent()); }
        if (settings.has("archiveDiffs")) { ec.setArchiveDiffs(settings.path("archiveDiffs").asBoolean()); changes.add("archiveDiffs=" + ec.isArchiveDiffs()); }
        if (settings.has("autoRollbackOnViolation")) { ec.setAutoRollbackOnViolation(settings.path("autoRollbackOnViolation").asBoolean()); changes.add("autoRollbackOnViolation=" + ec.isAutoRollbackOnViolation()); }
        if (settings.has("maxCorrections")) { ec.setMaxCorrections(Math.max(0, settings.path("maxCorrections").asInt())); changes.add("maxCorrections=" + ec.getMaxCorrections()); }
        if (settings.has("judgeMode")) { ec.setJudgeMode(settings.path("judgeMode").asText()); changes.add("judgeMode=" + ec.getJudgeMode()); }
        if (settings.has("judgeFallbackPolicy")) { ec.setJudgeFallbackPolicy(settings.path("judgeFallbackPolicy").asText()); changes.add("judgeFallbackPolicy=" + ec.getJudgeFallbackPolicy()); }
        if (!dryRun) {
            ec.save(workDir);
        }
        ObjectNode out = MAPPER.createObjectNode().put("ok", true).put("section", "enforcer").put("dryRun", dryRun);
        out.set("changes", MAPPER.valueToTree(changes));
        out.set("current", buildEnforcerSection(new ArrayList<>()));
        return out;
    }

    /** Formats a human-readable terminal report from {@link #explain}. */
    public static String formatText(ObjectNode report) {
        StringBuilder sb = new StringBuilder();
        sb.append('\n').append(BOLD).append(CYAN).append("  Kompile Environment & Configuration Overview").append(RESET).append('\n');
        sb.append(BOLD).append(CYAN).append("  ============================================").append(RESET).append('\n');

        if (report.has("install")) {
            JsonNode n = report.path("install");
            sb.append('\n').append(BOLD).append("  1. Installation").append(RESET).append('\n');
            sb.append("     Version:        ").append(n.path("cliVersion").asText())
                    .append(" (Java ").append(n.path("javaVersion").asText()).append(")\n");
            sb.append("     Home:           ").append(badge(n.path("homeInitialized").asBoolean()))
                    .append(' ').append(n.path("kompileHome").asText()).append('\n');
            if (n.has("variant")) {
                sb.append("     Distribution:   ").append(n.path("variant").asText())
                        .append(" / ").append(n.path("platform").asText())
                        .append(" (backend=").append(n.path("backendProfile").asText()).append(")\n");
            }
            sb.append("     Local runtime:  ").append(n.path("localRuntimeInstalled").asBoolean()
                    ? GREEN + "installed" + RESET : DIM + "slim harness only (no local ML/graph)" + RESET).append('\n');
        }

        if (report.has("harnesses")) {
            JsonNode n = report.path("harnesses");
            sb.append('\n').append(BOLD).append("  2. Agent Harnesses & Conversations").append(RESET).append('\n');
            List<String> installed = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            for (JsonNode h : n.path("cliHarnesses")) {
                if (h.path("installed").asBoolean()) installed.add(h.path("command").asText());
                else if (h.path("installable").asBoolean()) missing.add(h.path("command").asText());
            }
            sb.append("     Installed CLIs: ").append(installed.isEmpty() ? YELLOW + "none" + RESET : GREEN + String.join(", ", installed) + RESET).append('\n');
            if (!missing.isEmpty()) {
                sb.append("     Downloadable:   ").append(DIM).append(String.join(", ", missing)).append(RESET).append('\n');
            }
            sb.append("     Importable:     ").append(n.path("importableConversations").asInt()).append(" external conversation(s)\n");
        }

        if (report.has("auth")) {
            JsonNode n = report.path("auth");
            sb.append('\n').append(BOLD).append("  3. Stored Credentials (names only)").append(RESET).append('\n');
            if (n.path("storedCredentials").isEmpty()) {
                sb.append("     ").append(YELLOW).append("none stored in Kompile auth store").append(RESET).append('\n');
            } else {
                for (JsonNode c : n.path("storedCredentials")) {
                    sb.append("     - ").append(c.path("provider").asText()).append('/').append(c.path("name").asText())
                            .append(" [").append(c.path("type").asText()).append(']')
                            .append(c.path("active").asBoolean() ? " (active)" : "").append('\n');
                }
            }
        }

        if (report.has("subagents")) {
            JsonNode n = report.path("subagents");
            sb.append('\n').append(BOLD).append("  4. Subagents (").append(n.path("configFile").asText()).append(")").append(RESET).append('\n');
            sb.append("     Config file:    ").append(n.path("exists").asBoolean() ? GREEN + "customized" + RESET : YELLOW + "using built-in defaults" + RESET).append('\n');
            sb.append("     Concurrency:    max=").append(fmtCap(n.path("maxConcurrent").asInt(-1)))
                    .append(", per-session=").append(fmtCap(n.path("maxConcurrentPerSession").asInt(-1))).append('\n');
            JsonNode b = n.path("budgets");
            sb.append("     Budgets:        token=").append(b.path("defaultTokenBudget").asLong())
                    .append(", session=").append(b.path("defaultSessionTokenBudget").asLong())
                    .append(", active-time=").append(b.path("defaultWallClockMinutes").asLong()).append("m")
                    .append(", cost=$").append(b.path("defaultCostBudgetUsd").asDouble())
                    .append(", auto-resume=").append(b.path("workerAutoResume").asBoolean()).append('\n');
            JsonNode dr = n.path("routes").path("default");
            sb.append("     Default route:  ").append(dr.isObject()
                    ? GREEN + dr.path("provider").asText("") + (dr.hasNonNull("model") ? "/" + dr.path("model").asText() : "")
                            + (dr.hasNonNull("authenticationMethod") ? " [" + dr.path("authenticationMethod").asText() + "]" : "")
                            + (dr.hasNonNull("credentialName") ? " cred=" + dr.path("credentialName").asText() : "") + RESET
                    : YELLOW + "unset (subagents never borrow parent login)" + RESET).append('\n');
            sb.append("     Role routes:    ").append(n.path("routes").path("roles").size())
                    .append("  |  Model bans: ").append(n.path("bannedModels").size())
                    .append("  |  Failover: ").append(n.path("failoverEnabled").asBoolean()).append('\n');
        }

        if (report.has("chat")) {
            JsonNode n = report.path("chat");
            sb.append('\n').append(BOLD).append("  5. Chat & Auto-Compact").append(RESET).append('\n');
            sb.append("     Mode:           ").append(n.path("chatMode").asText("unconfigured"))
                    .append(n.hasNonNull("passthroughAgent") ? " (agent=" + n.path("passthroughAgent").asText() + ")" : "")
                    .append(n.hasNonNull("provider") ? " (provider=" + n.path("provider").asText() + ")" : "").append('\n');
            if (n.has("autoCompact")) {
                JsonNode c = n.path("autoCompact");
                sb.append("     Auto-compact:   ").append(c.path("enabled").asBoolean() ? "on" : "off")
                        .append(" (threshold=").append(Math.round(c.path("threshold").asDouble(0.8) * 100)).append("%)\n");
            }
            sb.append("     UI preset:      ").append(n.path("uiPreset").asText("classic")).append('\n');
        }

        if (report.has("harness")) {
            JsonNode n = report.path("harness");
            sb.append('\n').append(BOLD).append("  6. Performance Harness, Judge & Edit Coordination").append(RESET).append('\n');
            sb.append("     Judge:          ").append(n.path("judgeGlobalEnabled").asBoolean() && n.path("judgeEnabled").asBoolean() ? GREEN + "enabled" + RESET : YELLOW + "disabled" + RESET)
                    .append(" (mode=").append(n.path("judgeMode").asText("auto"))
                    .append(", effort=").append(n.path("judgeEffort").asText("low")).append(")\n");
            sb.append("     Edit locks:     mode=").append(n.path("editCoordinationMode").asText("enforce"))
                    .append(", lease=").append(n.path("editLockLeaseSeconds").asInt(600)).append("s\n");
        }

        if (report.has("processes")) {
            JsonNode n = report.path("processes");
            sb.append('\n').append(BOLD).append("  7. Background Process Limits").append(RESET).append('\n');
            sb.append("     Configured:     ").append(n.path("exists").asBoolean() ? GREEN + "custom" + RESET : DIM + "defaults (all unlimited)" + RESET)
                    .append(" | maxRuntime=").append(n.path("maxRuntimeMinutes").asLong()).append("m")
                    .append(", testTimeout=").append(n.path("testTimeoutMinutes").asLong()).append("m")
                    .append(", maxConcurrent=").append(n.path("maxConcurrent").asInt()).append('\n');
        }

        if (report.has("enforcer")) {
            JsonNode n = report.path("enforcer");
            sb.append('\n').append(BOLD).append("  8. Project Enforcer").append(RESET).append('\n');
            sb.append("     Project config: ").append(n.path("exists").asBoolean()
                    ? GREEN + "configured" + RESET + " (agent=" + n.path("agent").asText() + ", fallback=" + n.path("judgeFallbackPolicy").asText() + ")"
                    : DIM + "not configured for this project" + RESET).append('\n');
        }

        if (report.has("mcp")) {
            JsonNode n = report.path("mcp");
            JsonNode a = n.path("workspaceAssets");
            sb.append('\n').append(BOLD).append("  9. MCP Servers & Workspace Assets").append(RESET).append('\n');
            sb.append("     Custom MCP:     ").append(n.path("customMcpServers").size()).append(" server(s)\n");
            sb.append("     Assets:         skills=").append(a.path("globalSkills").asInt())
                    .append(", roles=").append(a.path("globalRoles").asInt())
                    .append(", memories=").append(a.path("globalMemories").asInt()).append("g/").append(a.path("projectMemories").asInt()).append("p")
                    .append(", extensions=").append(a.path("extensions").asInt())
                    .append(", conversations=").append(a.path("conversations").asInt())
                    .append(", code-index=").append(a.path("codeIndexPresent").asBoolean() ? "yes" : "no").append('\n');
        }

        if (report.has("lsp")) {
            JsonNode n = report.path("lsp");
            sb.append('\n').append(BOLD).append("  10. Language Servers (LSP)").append(RESET).append('\n');
            List<String> langs = new ArrayList<>();
            for (JsonNode item : n.path("installed")) langs.add(item.path("language").asText());
            sb.append("     Installed (").append(langs.size()).append("): ")
                    .append(langs.isEmpty() ? YELLOW + "none on PATH" + RESET : GREEN + String.join(", ", langs) + RESET).append('\n');
        }

        if (report.has("federation")) {
            JsonNode n = report.path("federation");
            sb.append('\n').append(BOLD).append("  11. Federation, Peers & Blob Stores").append(RESET).append('\n');
            sb.append("     Peer identity:  ").append(badge(n.path("peerIdentityInitialized").asBoolean()))
                    .append(n.hasNonNull("peerFingerprint") ? " (" + n.path("peerFingerprint").asText().substring(0, 16) + "…)" : "").append('\n');
            boolean listening = n.path("listenerRunning").asBoolean(false);
            JsonNode listener = n.path("listener");
            sb.append("     Peer listener:  ").append(listening
                    ? GREEN + "listening " + listener.path("bind").asText("127.0.0.1") + ":" + listener.path("port").asInt(0)
                    + (listener.path("pid").asLong(0) > 0 ? " (pid " + listener.path("pid").asLong() + ")" : "") + RESET
                    : DIM + "stopped" + RESET).append('\n');
            sb.append("     Peers:          ").append(n.path("peers").size()).append(" total (")
                    .append(n.path("tlsPeerCount").asInt()).append(" TLS)  |  Blob stores: ")
                    .append(n.path("blobStores").size()).append('\n');
        }

        if (report.has("sources")) {
            JsonNode n = report.path("sources");
            sb.append('\n').append(BOLD).append("  12. Harness Sources (Peers, Blob Stores, Local Dirs & External Harnesses)").append(RESET).append('\n');
            sb.append("     Configured:     ").append(n.path("configuredCount").asInt(0))
                    .append("  |  Auto-detected: ").append(n.path("autoDetectedCount").asInt(0))
                    .append("  |  Discovered unattached: ").append(n.path("discoveredUnattachedCount").asInt(0)).append('\n');
            for (JsonNode s : n.path("sources")) {
                sb.append("     - ").append(s.path("name").asText())
                        .append(" [").append(s.path("type").asText()).append(" | ").append(s.path("mode").asText())
                        .append(s.path("autoDetected").asBoolean(false) ? " | auto-detected" : "").append("]")
                        .append(" ref=").append(s.path("ref").asText())
                        .append(" components=").append(s.path("components")).append('\n');
            }
        }

        JsonNode recs = report.path("recommendations");
        if (recs.isArray() && !recs.isEmpty()) {
            sb.append('\n').append(BOLD).append("  Recommended Next Steps").append(RESET).append('\n');
            for (JsonNode r : recs) {
                sb.append("     - ").append(r.asText()).append('\n');
            }
        }

        if (report.has("quickCommands")) {
            sb.append('\n').append(BOLD).append("  Quick Reference").append(RESET).append('\n');
            var fields = report.path("quickCommands").fields();
            while (fields.hasNext()) {
                var e = fields.next();
                sb.append(String.format(Locale.ROOT, "     %-20s %s%n", e.getKey() + ":", e.getValue().asText()));
            }
        }
        return sb.toString();
    }

    /** Picks a ToS-compliant native CLI subagent route if claude or opencode is installed (never consumer agy/gemini). */
    private static ModelRung pickCompliantNativeSubagentRoute() {
        for (String candidate : List.of("claude", "opencode")) {
            if (SubprocessAgentRunner.resolveAgentBinary(candidate) != null) {
                String provider = "claude".equals(candidate) ? "anthropic" : "opencode";
                return new ModelRung(provider, null, null, null, null, "native");
            }
        }
        return null;
    }

    private static ModelRung parseRung(JsonNode node) {
        return new ModelRung(
                optText(node, "provider"),
                optText(node, "model"),
                optText(node, "credentialName"),
                optText(node, "label"),
                optText(node, "thinking"),
                optText(node, "authenticationMethod"));
    }

    private static ObjectNode rungToJson(ModelRung rung) {
        ObjectNode o = MAPPER.createObjectNode();
        if (rung.provider() != null) o.put("provider", rung.provider());
        if (rung.model() != null) o.put("model", rung.model());
        if (rung.authenticationMethod() != null) o.put("authenticationMethod", rung.authenticationMethod());
        if (rung.credentialName() != null) o.put("credentialName", rung.credentialName());
        if (rung.thinking() != null) o.put("thinking", rung.thinking());
        if (rung.label() != null) o.put("label", rung.label());
        return o;
    }

    private static String optText(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return (v != null && v.isTextual() && !v.asText().isBlank()) ? v.asText().trim() : null;
    }

    private static String badge(boolean ok) {
        return ok ? GREEN + "ready" + RESET : YELLOW + "not set up" + RESET;
    }

    private static String fmtCap(int value) {
        if (value < 0) return "unlimited";
        if (value == 0) return "disabled";
        return Integer.toString(value);
    }

    private static int countEntries(Path dir) {
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> s = Files.list(dir)) {
            return (int) s.filter(p -> !p.getFileName().toString().startsWith(".")).count();
        } catch (IOException e) {
            return 0;
        }
    }

    private static int countMarkdownFiles(Path dir) {
        return countFilesWithSuffix(dir, ".md");
    }

    private static int countFilesWithSuffix(Path dir, String suffix) {
        if (!Files.isDirectory(dir)) return 0;
        try (Stream<Path> s = Files.list(dir)) {
            return (int) s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(suffix)).count();
        } catch (IOException e) {
            return 0;
        }
    }
}
