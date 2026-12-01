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
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.onboarding.HarnessOnboardingService;
import ai.kompile.cli.main.onboarding.KompileExplainService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * One-stop MCP & chat tool allowing an agent to inspect and auto-configure a minimal Kompile
 * install: detect installed harnesses, download missing ones, import external harness
 * conversations, initialize local TLS peer identity, and connect to paired peers.
 */
public final class OnboardingTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Set<String> ACTIONS = Set.of(
            "inspect", "explain", "configure", "auto_configure", "import_all", "connect_peer");

    private final CoordinationStateManager coordination;

    public OnboardingTool(CoordinationStateManager coordination) {
        this.coordination = coordination;
    }

    @Override
    public String id() {
        return "onboarding";
    }

    @Override
    public String permissionKey() {
        return "edit";
    }

    @Override
    public String description() {
        return "Inspect, explain, and auto-configure a Kompile installation in one guided surface. "
                + "action=inspect|explain|configure|auto_configure|import_all|connect_peer. "
                + "inspect reports quick onboarding readiness (home, chat config, harnesses, importable stores, peers). "
                + "explain returns a full zero-secret overview of everything installed and configured (section=all|install|harnesses|auth|subagents|chat|harness|processes|enforcer|mcp|lsp|federation|commands). "
                + "configure updates easy-to-miss subsystems (section=subagents|harness|auto_compact|process_limits|chat|enforcer) with a settings object; dryRun=true by default, dryRun=false requires confirmed=true. "
                + "auto_configure previews by default (dryRun=true); pass dryRun=false and confirmed=true to initialize home + peer identity, download requested harnesses, configure starter chat and optional subagent/harness/autoCompact/processLimits/enforcer settings, import conversations, and/or pair a peer. "
                + "import_all imports conversations from all (or selected) detected external harnesses into Kompile. "
                + "connect_peer pairs and verifies a TLS peer (with optional starter state pull or zero-copy federated search).";
    }

    @Override
    public String compactHint() {
        return "Explain everything configured/installed (action=explain), tune subagents/judge/auto-compact/process-limits/enforcer (action=configure), or auto-configure harnesses, imports, and TLS peers. Mutations require confirmed=true.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode props = schema.putObject("properties");

        ArrayNode actions = props.putObject("action").put("type", "string").putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);

        props.putObject("section").put("type", "string")
                .put("description", "For action=explain: all|install|harnesses|auth|subagents|chat|harness|processes|enforcer|mcp|lsp|federation|sources|commands. "
                        + "For action=configure: subagents|harness|auto_compact|process_limits|chat|enforcer");
        props.putObject("settings").put("type", "object")
                .put("description", "For action=configure: subsystem-specific settings (e.g. subagents: applyRecommendedDefaults, maxConcurrent, maxConcurrentPerSession, defaultTokenBudget, defaultSessionTokenBudget, defaultWallClockMinutes, defaultCostBudgetUsd, defaultContextCeilingTok, workerAutoResume, workerResumeGraceSeconds, defaultRoute, roleRoutes, bannedModels, failoverEnabled, preloadTools, agentsMd, vendorPrompt; harness: judgeGlobalEnabled, judgeEnabled, judgeMode, judgeProvider, judgeModel, judgeEffort, autoSwapEnabled, rateLimitFallbackEnabled, editCoordinationMode, editLockLeaseSeconds; auto_compact: enabled, threshold, reserveTokens, contextWindowTokens, maxOutputTokens; process_limits: enabled, maxRuntimeMinutes, testTimeoutMinutes, idleTimeoutMinutes, maxConcurrent, testPatterns, excludePatterns; chat: chatMode, passthroughAgent, defaultProvider, defaultModel, temperature, maxTokens; enforcer: agent, archiveDiffs, autoRollbackOnViolation, maxCorrections, judgeMode, judgeFallbackPolicy)");
        props.putObject("probePeers").put("type", "boolean")
                .put("description", "For action=inspect|explain: probe live reachability/capabilities of registered TLS peers (default false)");
        props.putObject("dryRun").put("type", "boolean")
                .put("description", "For action=auto_configure|configure: preview planned changes without mutating (default true)");
        props.putObject("confirmed").put("type", "boolean")
                .put("description", "Required true for mutating actions (auto_configure/configure with dryRun=false, import_all, connect_peer)");
        props.putObject("initPeerIdentity").put("type", "boolean")
                .put("description", "For action=auto_configure: generate local TLS peer identity if absent (default true)");
        props.putObject("preferredHarness").put("type", "string")
                .put("description", "For action=auto_configure: preferred harness command (e.g. claude, codex, gemini, opencode, agy, pi)");
        props.putObject("overwriteChatConfig").put("type", "boolean")
                .put("description", "For action=auto_configure: overwrite an existing chat-config.json (default false)");
        props.putObject("configureSubagents").put("type", "boolean")
                .put("description", "For action=auto_configure: apply recommended subagent defaults (concurrency, auto-resume, ToS-compliant native route if claude/opencode installed)");
        props.putObject("autoAttachSources").put("type", "boolean")
                .put("description", "For action=auto_configure: automatically attach discovered peers, blob stores, and external harnesses as unified sources");
        props.putObject("subagents").put("type", "object")
                .put("description", "For action=auto_configure: optional subagent settings passed to configure(section=subagents)");
        props.putObject("harness").put("type", "object")
                .put("description", "For action=auto_configure: optional judge/edit-coordination settings passed to configure(section=harness)");
        props.putObject("autoCompact").put("type", "object")
                .put("description", "For action=auto_configure: optional auto-compact settings passed to configure(section=auto_compact)");
        props.putObject("processLimits").put("type", "object")
                .put("description", "For action=auto_configure: optional process timeout/limit settings passed to configure(section=process_limits)");
        props.putObject("enforcer").put("type", "object")
                .put("description", "For action=auto_configure: optional project enforcer settings passed to configure(section=enforcer)");
        props.putObject("installHarnesses").put("type", "array").putObject("items").put("type", "string");
        props.putObject("importConversations").put("type", "boolean")
                .put("description", "For action=auto_configure: import detected external conversations (default false)");
        props.putObject("importSources").put("type", "array").putObject("items").put("type", "string");
        props.putObject("sources").put("type", "array").putObject("items").put("type", "string");

        // Peer connection fields (either top-level for connect_peer or nested 'peer' object for auto_configure).
        props.putObject("peerName").put("type", "string");
        props.putObject("address").put("type", "string").put("description", "tls://host:port");
        props.putObject("fingerprint").put("type", "string").put("description", "Trusted peer SHA-256 certificate fingerprint");
        props.putObject("tokenFile").put("type", "string").put("description", "Owner-only local file containing the peer's pairing token");
        props.putObject("syncStarterState").put("type", "boolean")
                .put("description", "Pull starter skills/memories/roles/config after connecting (default false; federated search works without syncing)");
        props.putObject("syncComponents").put("type", "array").putObject("items").put("type", "string");

        ObjectNode peerObj = props.putObject("peer").put("type", "object");
        ObjectNode peerProps = peerObj.putObject("properties");
        peerProps.putObject("name").put("type", "string");
        peerProps.putObject("address").put("type", "string");
        peerProps.putObject("fingerprint").put("type", "string");
        peerProps.putObject("tokenFile").put("type", "string");
        peerProps.putObject("syncStarterState").put("type", "boolean");
        peerProps.putObject("syncComponents").put("type", "array").putObject("items").put("type", "string");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        if (params == null || !params.isObject()) {
            return ToolResult.error("Parameters must be a JSON object.");
        }
        String action = params.path("action").asText("").trim();
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown onboarding action: " + action
                    + " (expected: inspect, explain, configure, auto_configure, import_all, connect_peer)");
        }
        boolean dryRun = params.path("dryRun").asBoolean(true);
        boolean write = !"inspect".equals(action)
                && !"explain".equals(action)
                && !(("auto_configure".equals(action) || "configure".equals(action)) && dryRun);
        if (write && context.isSupervisedChild()) {
            return ToolResult.error("Delegated children cannot modify Kompile onboarding/profile state.");
        }
        context.checkPermission(write ? "edit" : "webfetch", "Onboarding: " + action);

        Path home = KompileHome.homeDirectory().toPath();
        HarnessOnboardingService svc = new HarnessOnboardingService(
                home, context.getWorkingDirectory(), coordination);
        KompileExplainService explainer = new KompileExplainService(
                home, context.getWorkingDirectory(), coordination);
        try {
            ObjectNode result = switch (action) {
                case "inspect" -> svc.inspect(params.path("probePeers").asBoolean(false));
                case "explain" -> explainer.explain(
                        params.path("section").asText("all"),
                        params.path("probePeers").asBoolean(false));
                case "configure" -> explainer.configureSection(
                        params.path("section").asText(""),
                        params.path("settings"),
                        dryRun,
                        params.path("confirmed").asBoolean(false));
                case "auto_configure" -> svc.autoConfigure(params, context, null);
                case "import_all" -> {
                    if (!params.path("confirmed").asBoolean(false)) {
                        throw new IllegalArgumentException("Explicit operator authorization required: confirmed=true.");
                    }
                    List<String> sources = new ArrayList<>();
                    JsonNode arr = params.hasNonNull("sources") ? params.path("sources") : params.path("importSources");
                    if (arr.isArray()) {
                        arr.forEach(n -> {
                            String v = n.asText("").trim();
                            if (!v.isEmpty()) sources.add(v);
                        });
                    }
                    yield svc.importConversations(sources, null, context);
                }
                case "connect_peer" -> {
                    String name = params.path("peerName").asText("").trim();
                    if (name.isEmpty()) throw new IllegalArgumentException("peerName is required for connect_peer.");
                    String addr = params.path("address").asText("").trim();
                    String fp = params.path("fingerprint").asText("").trim();
                    String tok = params.path("tokenFile").asText("").trim();
                    List<String> syncComps = new ArrayList<>();
                    if (params.path("syncComponents").isArray()) {
                        params.path("syncComponents").forEach(n -> syncComps.add(n.asText()));
                    }
                    yield svc.connectPeer(name, addr, fp, tok.isEmpty() ? null : Path.of(tok),
                            params.path("syncStarterState").asBoolean(false), syncComps,
                            params.path("confirmed").asBoolean(false));
                }
                default -> throw new IllegalArgumentException("Unknown onboarding action: " + action);
            };
            return result.path("ok").asBoolean(false)
                    ? ToolResult.success("onboarding: " + action, result.toPrettyString())
                    : ToolResult.error(result.toPrettyString());
        } catch (Exception e) {
            return ToolResult.error("Onboarding " + action + " failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }
}
