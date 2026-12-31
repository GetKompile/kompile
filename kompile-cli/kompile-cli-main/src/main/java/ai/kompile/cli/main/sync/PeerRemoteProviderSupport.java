/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelCatalogSelection;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelRouteCatalog;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.SetupWizard;
import ai.kompile.cli.main.chat.config.SubagentChatConfig;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.mcp.stdio.DirectSubagentRunnerStdio;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Server-side discovery and execution support for exposing a peer's configured remote/subscription
 * providers (Anthropic/Claude, OpenAI/Codex, Gemini/Agy, GitHub Copilot, OpenRouter, xAI, Z.ai,
 * OpenCode, etc.) and peer-hosted subagent runs over authenticated mTLS.
 *
 * <p>Credentials never leave the owning peer: all provider turns and subagents execute locally on
 * this host using this host's own credentials/CLIs, streaming output deltas back over mTLS.</p>
 */
public final class PeerRemoteProviderSupport {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final long CATALOG_CACHE_TTL_MS = 45_000L;
    private static final int PROVIDER_DISCOVERY_TIMEOUT_SECONDS = 8;
    private static final int MAX_TRANSCRIPT_JSONL_BYTES = 4 * 1024 * 1024;

    private static final Set<String> NON_REMOTE_PROVIDERS = Set.of(
            "kompile-local", "kompile-peer", "browser-webgpu", "kompile", "subagent");

    private static final Set<String> KNOWN_AUTH_METHODS = Set.of("oauth", "native", "api-key", "none");

    private static final Set<String> KNOWN_REMOTE_PROVIDERS = Set.of(
            "anthropic", "openai", "openai-codex", "gemini", "github-copilot", "openrouter",
            "xai", "zai", "opencode", "agy", "pi", "custom", "claude", "codex",
            "deepseek", "mistral", "groq", "together", "fireworks", "cohere", "bedrock",
            "vertex", "ollama", "lmstudio", "vllm", "llama-cpp");

    private static final List<String> SUBAGENT_CLI_CANDIDATES = List.of(
            "claude", "codex", "gemini", "agy", "opencode", "qwen", "pi");

    private record CacheEntry(long cachedAtMs, DiscoveredCatalog catalog) { }

    private static final Map<String, CacheEntry> CATALOG_CACHE = new ConcurrentHashMap<>();

    public record ExposedProviderRoute(
            String provider,
            String vendor,
            String label,
            String authMethod,
            String transport,
            String loginSummary) {
        public String routePrefix() {
            if (authMethod != null && !authMethod.isBlank() && !"provider-default".equalsIgnoreCase(authMethod)) {
                return provider + ":" + authMethod;
            }
            return provider;
        }
    }

    public record DiscoveredCatalog(
            ArrayNode models,
            ArrayNode providers,
            ArrayNode subagents) {
        DiscoveredCatalog copy() {
            return new DiscoveredCatalog(models.deepCopy(), providers.deepCopy(), subagents.deepCopy());
        }
    }

    public record SubagentRunResult(
            String output,
            String remoteSessionId,
            String agent,
            String provider,
            String model,
            ArrayNode transcriptTurns,
            String transcriptJsonl,
            boolean streamedLive,
            String via) { }

    private PeerRemoteProviderSupport() { }

    public static void clearCache() {
        CATALOG_CACHE.clear();
    }

    public static Set<String> normalizeExposedProviders(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null) continue;
            for (String token : item.split(",")) {
                String clean = token.trim().toLowerCase(Locale.ROOT);
                if (!clean.isEmpty()) {
                    normalized.add(clean);
                }
            }
        }
        return Set.copyOf(normalized);
    }

    public static boolean isProviderExposed(String providerId, Set<String> exposedProviders) {
        if (providerId == null || providerId.isBlank()) {
            return false;
        }
        String norm = providerId.trim().toLowerCase(Locale.ROOT);
        if (NON_REMOTE_PROVIDERS.contains(norm) || norm.startsWith("peer:")) {
            return false;
        }
        if (exposedProviders == null || exposedProviders.isEmpty()) {
            return true;
        }
        if (exposedProviders.contains(norm) || exposedProviders.contains("*") || exposedProviders.contains("all")) {
            return true;
        }
        String vendor = SetupWizard.vendorForProvider(norm);
        return vendor != null && exposedProviders.contains(vendor.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns true when {@code token} names a known remote/subscription provider (optionally
     * suffixed with {@code :<authMethod>} such as {@code anthropic:oauth} or {@code openai:api-key}).
     * HuggingFace org prefixes like {@code Qwen}, {@code meta-llama}, {@code unsloth} return false.
     */
    public static boolean isRemoteProviderSegment(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String trimmed = token.trim();
        boolean explicitPrefix = trimmed.toLowerCase(Locale.ROOT).startsWith("provider:");
        String raw = explicitPrefix ? trimmed.substring("provider:".length()) : trimmed;
        String providerPart = raw;
        boolean hasExplicitAuth = false;
        int colon = raw.indexOf(':');
        if (colon > 0) {
            String authPart = raw.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
            if (!KNOWN_AUTH_METHODS.contains(authPart)) {
                return false;
            }
            hasExplicitAuth = true;
            providerPart = raw.substring(0, colon).trim();
        }
        // Bare capitalized org names (e.g. HuggingFace "Qwen/...", "Mistral/...", "DeepSeek/...")
        // are local model repo ids unless explicitly prefixed with "provider:" or ":<authMethod>".
        if (!explicitPrefix && !hasExplicitAuth && !providerPart.equals(providerPart.toLowerCase(Locale.ROOT))) {
            return false;
        }
        String normProvider = providerPart.toLowerCase(Locale.ROOT);
        if (normProvider.isEmpty() || NON_REMOTE_PROVIDERS.contains(normProvider)) {
            return false;
        }
        if (KNOWN_REMOTE_PROVIDERS.contains(normProvider)) {
            return true;
        }
        ChatProvider registered = ChatProviderRegistry.find(normProvider);
        return registered != null && !NON_REMOTE_PROVIDERS.contains(registered.id().toLowerCase(Locale.ROOT));
    }

    /** Splits a remote provider token (e.g. {@code anthropic:oauth} or {@code provider:openai:api-key}). */
    public static String[] splitProviderAndAuth(String token) {
        if (token == null) return new String[]{"", ""};
        String raw = token.trim();
        if (raw.toLowerCase(Locale.ROOT).startsWith("provider:")) {
            raw = raw.substring("provider:".length());
        }
        int colon = raw.indexOf(':');
        if (colon > 0 && colon < raw.length() - 1) {
            String p = raw.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String a = raw.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
            if (KNOWN_AUTH_METHODS.contains(a)) {
                return new String[]{p, a};
            }
        }
        return new String[]{raw.toLowerCase(Locale.ROOT), ""};
    }

    /**
     * Discovers all configured remote/subscription provider routes on this peer (filtered by
     * {@code exposedProviders} when non-empty). Never reads or returns secret material.
     */
    public static List<ExposedProviderRoute> discoverConfiguredRoutes(
            Path kompileHome, Path workDir, Set<String> exposedProviders) {
        Map<String, ExposedProviderRoute> routes = new LinkedHashMap<>();

        // 1. Credentials stored in <kompileHome>/auth.json (OAuth subscriptions + API keys)
        try {
            CredentialStore store = new CredentialStore(kompileHome.resolve(CredentialStore.AUTH_FILE));
            for (CredentialStore.CredentialInfo info : store.list()) {
                if (info == null || info.providerId() == null || info.providerId().isBlank()) continue;
                String mappedProvider = mapCredentialProvider(info.providerId());
                String mappedAuth = mapCredentialAuthMethod(info.providerId(), info.type());
                if (!isProviderExposed(mappedProvider, exposedProviders)) continue;
                addRoute(routes, mappedProvider, mappedAuth,
                        describeLoginSummary(mappedAuth, info.identity(), info.credentialName()));
            }
        } catch (Exception ignored) {
            // Credential store absent or unreadable — continue with env / CLI routes.
        }

        // 2. Environment API keys for registered direct providers
        for (ChatProvider p : ChatProviderRegistry.directProviders()) {
            String id = p.id();
            if (!isProviderExposed(id, exposedProviders)) continue;
            String envVar = p.environmentVariable();
            if (envVar != null && !envVar.isBlank()) {
                String val = System.getenv(envVar);
                if (val != null && !val.isBlank()) {
                    addRoute(routes, id, "api-key", "env:" + envVar);
                }
            }
        }

        // 3. Active project/global ChatConfig provider (covers custom endpoints and active defaults)
        try {
            ChatConfig active = workDir != null ? ChatConfig.loadEffective(workDir) : ChatConfig.loadGlobalOrFromEnv();
            if (active != null && active.isValid() && active.getProvider() != null) {
                String p = active.getProvider().trim().toLowerCase(Locale.ROOT);
                if (isProviderExposed(p, exposedProviders)) {
                    String auth = active.getAuthenticationMethod();
                    if (auth == null || auth.isBlank()) {
                        auth = active.isClaudeCliNative() || active.isAgyCliNative() || active.isOpenCodeNative()
                                ? "native" : "api-key";
                    }
                    addRoute(routes, p, auth, active.describeLogin());
                }
            }
        } catch (Exception ignored) { }

        // 4. Native CLI subscription routes whose binary is available on PATH
        if (isExecutableOnPath("claude") && isProviderExposed("anthropic", exposedProviders)) {
            addRoute(routes, "anthropic", "native", "claude CLI login");
        }
        if (isExecutableOnPath("agy") && isProviderExposed("gemini", exposedProviders)) {
            addRoute(routes, "gemini", "native", "agy CLI login");
        }
        if (isExecutableOnPath("opencode") && isProviderExposed("opencode", exposedProviders)) {
            addRoute(routes, "opencode", "native", "opencode CLI");
        }

        return List.copyOf(routes.values());
    }

    /**
     * Discovers exposed remote/subscription provider models and peer-hosted subagent targets on
     * this peer, with short TTL caching and bounded parallel discovery.
     */
    public static DiscoveredCatalog discoverCatalog(
            Path kompileHome, Path workDir, Set<String> exposedProviders) {
        String cacheKey = kompileHome.toAbsolutePath().normalize() + "|"
                + (workDir == null ? "" : workDir.toAbsolutePath().normalize()) + "|"
                + String.join(",", exposedProviders == null ? Set.of() : exposedProviders);
        CacheEntry cached = CATALOG_CACHE.get(cacheKey);
        long now = System.currentTimeMillis();
        if (cached != null && (now - cached.cachedAtMs()) < CATALOG_CACHE_TTL_MS) {
            return cached.catalog().copy();
        }

        List<ExposedProviderRoute> routes = discoverConfiguredRoutes(kompileHome, workDir, exposedProviders);
        ArrayNode modelsArr = MAPPER.createArrayNode();
        ArrayNode providersArr = MAPPER.createArrayNode();
        ArrayNode subagentsArr = discoverSubagentEntries();

        if (!routes.isEmpty()) {
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(4, routes.size()), r -> {
                Thread t = new Thread(r, "kompile-peer-provider-discovery");
                t.setDaemon(true);
                return t;
            });
            try {
                List<Callable<RouteDiscoveryOutcome>> tasks = new ArrayList<>();
                for (ExposedProviderRoute route : routes) {
                    tasks.add(() -> discoverRouteModels(kompileHome, workDir, route));
                }
                List<Future<RouteDiscoveryOutcome>> futures =
                        pool.invokeAll(tasks, PROVIDER_DISCOVERY_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                for (int i = 0; i < futures.size(); i++) {
                    ExposedProviderRoute route = routes.get(i);
                    Future<RouteDiscoveryOutcome> f = futures.get(i);
                    RouteDiscoveryOutcome outcome = null;
                    if (!f.isCancelled()) {
                        try {
                            outcome = f.get();
                        } catch (Exception ignored) { }
                    }
                    List<LiveModelDiscovery.Model> found = outcome != null ? outcome.models() : List.of();
                    ObjectNode pNode = providersArr.addObject();
                    pNode.put("provider", route.provider());
                    pNode.put("vendor", route.vendor());
                    pNode.put("label", route.label());
                    pNode.put("authMethod", route.authMethod());
                    pNode.put("transport", route.transport());
                    pNode.put("login", route.loginSummary());
                    pNode.put("routePrefix", route.routePrefix());
                    pNode.put("modelCount", found.size());
                    if (outcome != null && outcome.note() != null && !outcome.note().isBlank()) {
                        pNode.put("note", outcome.note());
                    }

                    for (LiveModelDiscovery.Model m : found) {
                        if (m == null || m.id() == null || m.id().isBlank()) continue;
                        ObjectNode entry = modelsArr.addObject();
                        String compositeId = route.routePrefix() + "/" + m.id();
                        entry.put("id", compositeId);
                        entry.put("modelId", m.id());
                        entry.put("kind", "provider");
                        entry.put("remoteProvider", route.provider());
                        entry.put("vendor", route.vendor());
                        entry.put("providerLabel", route.label());
                        entry.put("authMethod", route.authMethod());
                        entry.put("transport", route.transport());
                        entry.put("login", route.loginSummary());
                        entry.put("local", false);
                        entry.put("serving", true);
                        if (m.contextWindow() > 0) {
                            entry.put("contextWindow", m.contextWindow());
                        }
                        if (m.variants() != null && !m.variants().isEmpty()) {
                            entry.set("thinkingVariants", MAPPER.valueToTree(m.variants()));
                        }
                        if (m.variantLabels() != null && !m.variantLabels().isEmpty()) {
                            entry.set("thinkingLabels", MAPPER.valueToTree(m.variantLabels()));
                        }
                        if (m.defaultVariant() != null && !m.defaultVariant().isBlank()) {
                            entry.put("defaultThinking", m.defaultVariant());
                        }
                    }
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } finally {
                pool.shutdownNow();
            }
        }

        DiscoveredCatalog catalog = new DiscoveredCatalog(modelsArr, providersArr, subagentsArr);
        CATALOG_CACHE.put(cacheKey, new CacheEntry(now, catalog.copy()));
        return catalog;
    }

    /**
     * Executes one chat turn against a remote/subscription provider configured on this peer using
     * {@link DirectLlmClient}, streaming live content and thinking deltas over mTLS.
     */
    public static PeerModelHandler.ChatResult executeRemoteProviderChat(
            Path kompileHome,
            Path workDir,
            String remoteProvider,
            String remoteAuthMethod,
            String remoteModelId,
            ObjectNode requestPayload,
            boolean streaming,
            Consumer<String> deltaConsumer,
            Consumer<String> thinkingConsumer) throws Exception {
        ChatConfig cfg = buildRemoteChatConfig(kompileHome, workDir, remoteProvider, remoteAuthMethod, remoteModelId);
        if (requestPayload != null) {
            String thinking = extractThinking(requestPayload);
            if (!thinking.isEmpty()) {
                cfg.setThinking(thinking);
            }
        }
        Path effectiveDir = workDir != null ? workDir : Path.of(System.getProperty("user.dir", "."));
        DirectLlmClient client = new DirectLlmClient(cfg, MAPPER, effectiveDir);

        // Apply generation controls forwarded by the calling peer.
        if (requestPayload != null) {
            JsonNode maxTok = requestPayload.hasNonNull("maxTokens") ? requestPayload.get("maxTokens")
                    : (requestPayload.hasNonNull("maxOutputTokens") ? requestPayload.get("maxOutputTokens")
                    : requestPayload.get("max_tokens"));
            if (maxTok != null && maxTok.isNumber() && maxTok.asInt() > 0) {
                client.setWireMaxOutputTokens(maxTok.asInt());
            }
            if (requestPayload.hasNonNull("temperature") && requestPayload.get("temperature").isNumber()) {
                client.setWireTemperature(requestPayload.get("temperature").asDouble());
            }
            JsonNode topP = requestPayload.hasNonNull("top_p") ? requestPayload.get("top_p")
                    : requestPayload.get("topP");
            if (topP != null && topP.isNumber()) {
                client.setWireTopP(topP.asDouble());
            }
            JsonNode respFmt = requestPayload.hasNonNull("response_format") ? requestPayload.get("response_format")
                    : requestPayload.get("responseFormat");
            if (respFmt != null && !respFmt.isNull()) {
                client.setWireResponseFormat(respFmt);
            }
        }

        // Hydrate history, system prompt, current turn, tool results, attachments, and tool defs.
        JsonNode structured = requestPayload != null ? requestPayload.path("request") : null;
        ArrayNode messagesNode = structured != null && structured.path("messages").isArray()
                ? (ArrayNode) structured.path("messages") : MAPPER.createArrayNode();
        ArrayNode toolsNode = structured != null && structured.path("tools").isArray()
                ? (ArrayNode) structured.path("tools") : null;
        ArrayNode toolDefs = convertServingToolsToToolDefs(toolsNode);

        HydratedTurn hydrated = hydrateClientMessages(client, messagesNode, remoteModelId);

        StringBuilder reasoningBuffer = new StringBuilder();
        java.util.concurrent.atomic.AtomicBoolean streamedAny = new java.util.concurrent.atomic.AtomicBoolean(false);
        client.setOutputConsumer(chunk -> {
            if (chunk == null || chunk.isEmpty()) return;
            streamedAny.set(true);
            if (streaming && deltaConsumer != null) {
                deltaConsumer.accept(chunk);
            }
        });
        client.setThinkingConsumer(chunk -> {
            if (chunk == null || chunk.isEmpty()) return;
            reasoningBuffer.append(chunk);
            streamedAny.set(true);
            if (streaming && thinkingConsumer != null) {
                thinkingConsumer.accept(chunk);
            }
        });

        DirectLlmClient.StreamResult sr = client.streamChat(
                hydrated.userMessage(),
                hydrated.systemPrompt(),
                toolDefs,
                hydrated.toolResults(),
                remoteModelId,
                hydrated.attachments());

        ObjectNode body = MAPPER.createObjectNode();
        if (sr.failed) {
            int status = sr.failureStatusCode > 0 ? sr.failureStatusCode : 502;
            body.put("error", sr.failureMessage != null && !sr.failureMessage.isBlank()
                    ? sr.failureMessage : (sr.text != null ? sr.text : "Remote provider request failed"));
            body.put("finishReason", "error: " + body.path("error").asText());
            if (sr.isContextOverflow()) {
                body.put("errorKind", "CONTEXT_LENGTH_EXCEEDED");
            }
            String via = "peer-provider:" + cfg.getProvider()
                    + (cfg.getAuthenticationMethod() != null ? ":" + cfg.getAuthenticationMethod() : "");
            return new PeerModelHandler.ChatResult(status, MAPPER.writeValueAsString(body), via, streamedAny.get());
        }

        body.put("content", sr.text == null ? "" : sr.text);
        if (!reasoningBuffer.isEmpty()) {
            body.put("reasoningContent", reasoningBuffer.toString());
        }
        if (sr.cancelled) {
            body.put("finishReason", "cancelled");
        } else if (sr.isTruncatedDetected()) {
            body.put("finishReason", "length");
        } else if (sr.toolCalls != null && !sr.toolCalls.isEmpty()) {
            body.put("finishReason", "tool_calls");
        } else {
            body.put("finishReason", "stop");
        }
        body.put("promptTokens", Math.max(0L, sr.inputTokens));
        body.put("completionTokens", Math.max(0L, sr.outputTokens));
        if (sr.cacheReadTokens > 0L) body.put("cacheReadTokens", sr.cacheReadTokens);
        if (sr.cacheCreationTokens > 0L) body.put("cacheCreationTokens", sr.cacheCreationTokens);
        if (sr.reasoningTokens > 0L) body.put("reasoningTokens", sr.reasoningTokens);
        if (sr.vendorCostUsd >= 0.0) body.put("vendorCostUsd", sr.vendorCostUsd);
        if (sr.billingSource != null && !sr.billingSource.isBlank()) body.put("billingSource", sr.billingSource);

        if (sr.toolCalls != null && !sr.toolCalls.isEmpty()) {
            ArrayNode callsArr = body.putArray("toolCalls");
            for (ToolCallOutput tc : sr.toolCalls) {
                if (tc == null || tc.name == null || tc.name.isBlank()) continue;
                ObjectNode c = callsArr.addObject();
                c.put("id", tc.id != null ? tc.id : "");
                c.put("name", tc.name);
                c.set("arguments", tc.arguments != null && tc.arguments.isObject()
                        ? tc.arguments.deepCopy() : MAPPER.createObjectNode());
            }
        }

        String via = "peer-provider:" + cfg.getProvider()
                + (cfg.getAuthenticationMethod() != null ? ":" + cfg.getAuthenticationMethod() : "");
        return new PeerModelHandler.ChatResult(200, MAPPER.writeValueAsString(body), via, streamedAny.get());
    }

    /**
     * Executes a full Kompile or vendor CLI subagent session on this peer, streaming live output
     * deltas back over mTLS and returning the persisted transcript so the calling peer can copy it.
     */
    public static SubagentRunResult executePeerSubagent(
            Path kompileHome,
            Path defaultWorkDir,
            JsonNode request,
            boolean allowModels,
            boolean allowProviders,
            Set<String> exposedProviders,
            Consumer<String> deltaConsumer,
            Consumer<String> statusConsumer) throws Exception {
        String agent = request.path("agent").asText("kompile").trim();
        if (agent.isEmpty()) agent = "kompile";
        String prompt = request.path("prompt").asText("");
        if (prompt.isBlank()) {
            throw new IllegalArgumentException("prompt is required for model_subagent_run.");
        }
        String description = request.path("description").asText("Peer subagent task").trim();
        String role = optText(request, "role");
        String provider = optText(request, "provider");
        String model = optText(request, "model");
        String authMethod = optText(request, "authentication_method");
        if (authMethod == null) authMethod = optText(request, "authMethod");
        String thinking = optText(request, "thinking");
        String credential = optText(request, "credential");
        Long tokenBudget = request.hasNonNull("tokenBudget") && request.get("tokenBudget").isNumber()
                ? request.get("tokenBudget").asLong() : null;
        Double costBudgetUsd = request.hasNonNull("costBudgetUsd") && request.get("costBudgetUsd").isNumber()
                ? request.get("costBudgetUsd").asDouble() : null;
        Long contextCeilingTok = request.hasNonNull("contextCeilingTok") && request.get("contextCeilingTok").isNumber()
                ? request.get("contextCeilingTok").asLong() : null;

        // Enforce permission boundaries: local-only model subagent allowed under allowModels or allowProviders;
        // remote/subscription provider or vendor CLI subagent requires allowProviders + allowlist.
        boolean targetsLocalModel = "kompile-local".equalsIgnoreCase(provider);
        if (targetsLocalModel) {
            if (!allowModels && !allowProviders) {
                throw new IOException("Peer local-model subagent execution is disabled (--allow-models or --allow-providers required).");
            }
        } else {
            if (!allowProviders) {
                throw new IOException("Peer remote-provider/subagent execution is disabled. "
                        + "Restart the peer listener with --allow-providers to expose remote providers and subagents.");
            }
            if (provider != null && !isProviderExposed(provider, exposedProviders)) {
                throw new IOException("Provider '" + provider + "' is not in this peer's exposedProviders allowlist.");
            }
            if (!"kompile".equalsIgnoreCase(agent) && !"general".equalsIgnoreCase(agent)) {
                String vendorProvider = mapAgentToProvider(agent);
                if (vendorProvider != null && !isProviderExposed(vendorProvider, exposedProviders)) {
                    throw new IOException("Subagent '" + agent + "' (" + vendorProvider
                            + ") is not in this peer's exposedProviders allowlist.");
                }
            }
        }

        Path effectiveWorkDir = defaultWorkDir != null
                ? defaultWorkDir.toAbsolutePath().normalize()
                : Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        String requestedDir = optText(request, "projectDir");
        if (requestedDir != null) {
            Path candidate = Path.of(requestedDir).toAbsolutePath().normalize();
            if (!Files.isDirectory(candidate)) {
                throw new IllegalArgumentException("Requested projectDir does not exist on peer: " + requestedDir);
            }
            effectiveWorkDir = candidate;
        }

        if (statusConsumer != null) {
            statusConsumer.accept("Starting peer subagent '" + agent + "'"
                    + (provider != null ? " (provider=" + provider + ")" : "")
                    + (model != null ? " model=" + model : ""));
        }

        RoleManager roleManager = new RoleManager(effectiveWorkDir);
        DirectSubagentRunnerStdio runner = new DirectSubagentRunnerStdio(effectiveWorkDir, roleManager);
        java.util.concurrent.atomic.AtomicBoolean streamed = new java.util.concurrent.atomic.AtomicBoolean(false);
        if (deltaConsumer != null) {
            runner.setLiveOutputConsumer(chunk -> {
                if (chunk != null && !chunk.isEmpty()) {
                    streamed.set(true);
                    deltaConsumer.accept(chunk);
                }
            });
        }

        AgentConfig.Builder builder = AgentConfig.builder(agent)
                .displayName(agent.substring(0, 1).toUpperCase(Locale.ROOT) + agent.substring(1))
                .description(description)
                .systemPrompt(prompt)
                .isSubagent(true)
                .canSpawnSubagents(false)
                .roleName(role)
                .providerOverride(provider)
                .modelOverride(model)
                .authenticationMethodOverride(authMethod)
                .thinkingOverride(thinking)
                .credentialOverride(credential)
                .tokenBudget(tokenBudget)
                .costBudgetUsd(costBudgetUsd)
                .contextCeilingTok(contextCeilingTok);

        String output = runner.runSubagent(builder.build(), prompt);
        String remoteSessionId = runner.lastResumableChildId();

        // Collect persisted transcript turns + raw transcript text so the caller can copy the conversation locally.
        ArrayNode turnsArr = MAPPER.createArrayNode();
        String transcriptJsonl = "";
        if (remoteSessionId != null && !remoteSessionId.isBlank()) {
            Path conversationsDir = kompileHome.resolve("conversations");
            Path transcriptFile = conversationsDir.resolve(remoteSessionId + ".txt");
            if (Files.isRegularFile(transcriptFile)) {
                try {
                    long size = Files.size(transcriptFile);
                    if (size <= MAX_TRANSCRIPT_JSONL_BYTES) {
                        transcriptJsonl = Files.readString(transcriptFile, StandardCharsets.UTF_8);
                    }
                    KompileAdapter adapter = new KompileAdapter(conversationsDir);
                    List<ChatTurn> turns = adapter.readTurns(remoteSessionId);
                    if (turns != null) {
                        for (ChatTurn t : turns) {
                            if (t == null) continue;
                            ObjectNode tn = turnsArr.addObject();
                            tn.put("role", t.role() != null ? t.role() : "assistant");
                            tn.put("content", t.content() != null ? t.content() : "");
                            if (t.timestamp() != null) tn.put("timestamp", t.timestamp().toString());
                        }
                    }
                } catch (Exception ignored) { }
            }
        }
        if (turnsArr.isEmpty()) {
            ObjectNode userTurn = turnsArr.addObject();
            userTurn.put("role", "user");
            userTurn.put("content", prompt);
            ObjectNode assistantTurn = turnsArr.addObject();
            assistantTurn.put("role", "assistant");
            assistantTurn.put("content", output == null ? "" : output);
        }

        String via = "peer-subagent:" + agent + (provider != null ? ":" + provider : "");
        return new SubagentRunResult(
                output == null ? "" : output,
                remoteSessionId == null ? "" : remoteSessionId,
                agent,
                provider == null ? "" : provider,
                model == null ? "" : model,
                turnsArr,
                transcriptJsonl,
                streamed.get(),
                via);
    }

    // =========================================================================
    // Internal helpers
    // =========================================================================

    private record RouteDiscoveryOutcome(List<LiveModelDiscovery.Model> models, String note) { }

    private static RouteDiscoveryOutcome discoverRouteModels(
            Path kompileHome, Path workDir, ExposedProviderRoute route) {
        try {
            ChatConfig cfg = buildRemoteChatConfig(kompileHome, workDir, route.provider(), route.authMethod(), null);
            ModelDiscovery.Result res = ModelRouteCatalog.discover(cfg);
            if (res != null && res.isUsable() && res.models() != null && !res.models().isEmpty()) {
                return new RouteDiscoveryOutcome(res.models(), res.message());
            }
            // Fall back to last-known-good cached catalog if live probe failed or timed out.
            ModelCatalogSelection.CatalogList fallback =
                    ModelCatalogSelection.listForPicker(res, cfg.getProvider());
            if (fallback != null && fallback.models() != null && !fallback.models().isEmpty()) {
                List<LiveModelDiscovery.Model> list = new ArrayList<>();
                for (String id : fallback.models()) {
                    if (id != null && !id.isBlank()) {
                        list.add(new LiveModelDiscovery.Model(id, List.of(), Map.of(), "", false, "peer:cached", 0, 0));
                    }
                }
                return new RouteDiscoveryOutcome(list, fallback.banner());
            }
            return new RouteDiscoveryOutcome(List.of(), res != null ? res.message() : "No models discovered");
        } catch (Exception e) {
            return new RouteDiscoveryOutcome(List.of(), e.getMessage());
        }
    }

    static ChatConfig buildRemoteChatConfig(
            Path kompileHome, Path workDir, String remoteProvider, String remoteAuthMethod, String remoteModelId) {
        String provider = remoteProvider == null ? "" : remoteProvider.trim().toLowerCase(Locale.ROOT);
        if (provider.isEmpty() || NON_REMOTE_PROVIDERS.contains(provider) || provider.startsWith("peer:")) {
            throw new IllegalArgumentException("Invalid remote provider for peer serving: '" + remoteProvider + "'");
        }
        String auth = remoteAuthMethod == null ? "" : remoteAuthMethod.trim().toLowerCase(Locale.ROOT);
        if (ChatConfig.isLegacyOpenAiSubscriptionProvider(provider)) {
            provider = "openai";
            if (auth.isEmpty()) auth = "oauth";
        }
        ChatConfig base = null;
        try {
            base = workDir != null ? ChatConfig.loadEffective(workDir) : ChatConfig.loadGlobalOrFromEnv();
        } catch (Exception ignored) { }
        if (base == null) {
            base = new ChatConfig();
        }
        ChatConfig cfg = SubagentChatConfig.configure(base, provider, remoteModelId, null, auth.isEmpty() ? null : auth);
        if (remoteModelId != null && !remoteModelId.isBlank()) {
            cfg.setModel(remoteModelId.trim());
        }
        return cfg;
    }

    private record HydratedTurn(
            String systemPrompt,
            String userMessage,
            List<ToolCallResultInput> toolResults,
            List<AttachmentInput> attachments) { }

    private static HydratedTurn hydrateClientMessages(
            DirectLlmClient client, ArrayNode messages, String modelOverride) {
        StringBuilder systemBuilder = new StringBuilder();
        List<JsonNode> nonSystem = new ArrayList<>();
        for (JsonNode msg : messages) {
            if (msg == null || !msg.isObject()) continue;
            String role = msg.path("role").asText("").trim().toLowerCase(Locale.ROOT);
            if ("system".equals(role)) {
                String text = msg.path("content").asText("");
                if (!text.isEmpty()) {
                    if (!systemBuilder.isEmpty()) systemBuilder.append("\n\n");
                    systemBuilder.append(text);
                }
            } else {
                nonSystem.add(msg);
            }
        }

        // Peel trailing user message and/or trailing tool result messages for the active streamChat() turn.
        String currentUserMessage = null;
        List<AttachmentInput> currentAttachments = new ArrayList<>();
        List<ToolCallResultInput> currentToolResults = new ArrayList<>();

        int end = nonSystem.size();
        if (end > 0 && "user".equalsIgnoreCase(nonSystem.get(end - 1).path("role").asText(""))) {
            JsonNode lastUser = nonSystem.get(--end);
            currentUserMessage = lastUser.path("content").asText("");
            extractInlineImages(lastUser.path("images"), currentAttachments);
        }
        int toolStart = end;
        while (toolStart > 0 && "tool".equalsIgnoreCase(nonSystem.get(toolStart - 1).path("role").asText(""))) {
            toolStart--;
        }
        if (toolStart < end) {
            for (int i = toolStart; i < end; i++) {
                currentToolResults.add(toToolCallResultInput(nonSystem.get(i)));
            }
            end = toolStart;
        }

        // Replay earlier turns into client's wire history.
        int i = 0;
        while (i < end) {
            JsonNode msg = nonSystem.get(i);
            String role = msg.path("role").asText("").trim().toLowerCase(Locale.ROOT);
            switch (role) {
                case "user" -> {
                    List<AttachmentInput> imgs = new ArrayList<>();
                    extractInlineImages(msg.path("images"), imgs);
                    client.addReplayedUserTurn(msg.path("content").asText(""), imgs, modelOverride);
                    i++;
                }
                case "assistant" -> {
                    String content = msg.path("content").asText("");
                    if (!content.isEmpty()) {
                        client.addToHistory("assistant", content);
                    }
                    JsonNode calls = msg.has("toolCalls") ? msg.get("toolCalls") : msg.get("tool_calls");
                    if (calls != null && calls.isArray() && !calls.isEmpty()) {
                        List<ReplayedToolCallInput> replayed = new ArrayList<>();
                        for (JsonNode c : calls) {
                            String name = c.path("name").asText("");
                            if (name.isBlank()) continue;
                            String callId = c.path("id").asText("call_" + replayed.size());
                            JsonNode args = c.path("arguments");
                            String argsJson = args.isTextual() ? args.asText() : args.toString();
                            replayed.add(new ReplayedToolCallInput(name, callId, argsJson));
                        }
                        if (!replayed.isEmpty()) {
                            client.addReplayedToolCalls(replayed, modelOverride);
                        }
                    }
                    i++;
                }
                case "tool" -> {
                    List<ToolCallResultInput> batch = new ArrayList<>();
                    while (i < end && "tool".equalsIgnoreCase(nonSystem.get(i).path("role").asText(""))) {
                        batch.add(toToolCallResultInput(nonSystem.get(i)));
                        i++;
                    }
                    if (!batch.isEmpty()) {
                        client.addReplayedToolResults(batch, modelOverride);
                    }
                }
                default -> i++;
            }
        }

        if (currentUserMessage == null && currentToolResults.isEmpty()) {
            currentUserMessage = "";
        }
        return new HydratedTurn(systemBuilder.toString(), currentUserMessage, currentToolResults, currentAttachments);
    }

    private static ToolCallResultInput toToolCallResultInput(JsonNode msg) {
        String callId = msg.hasNonNull("toolCallId") ? msg.path("toolCallId").asText("")
                : msg.path("tool_call_id").asText("");
        String name = msg.path("name").asText("");
        String output = msg.path("content").asText("");
        List<AttachmentInput> imgs = new ArrayList<>();
        extractInlineImages(msg.path("images"), imgs);
        return new ToolCallResultInput(callId, name, output, false, imgs);
    }

    private static void extractInlineImages(JsonNode imagesNode, List<AttachmentInput> out) {
        if (imagesNode == null || !imagesNode.isArray()) return;
        for (JsonNode img : imagesNode) {
            if (!img.isObject()) continue;
            String mime = img.path("mimeType").asText("image/png");
            String b64 = img.path("base64Data").asText("");
            String path = img.path("path").asText("peer-image");
            if (!b64.isBlank()) {
                out.add(new AttachmentInput(path, mime, true, b64, null));
            }
        }
    }

    private static ArrayNode convertServingToolsToToolDefs(ArrayNode servingTools) {
        if (servingTools == null || servingTools.isEmpty()) {
            return MAPPER.createArrayNode();
        }
        ArrayNode defs = MAPPER.createArrayNode();
        for (JsonNode t : servingTools) {
            if (t == null || !t.isObject()) continue;
            String name = t.path("name").asText("");
            if (name.isBlank()) continue;
            ObjectNode def = defs.addObject();
            def.put("name", name);
            def.put("description", t.path("description").asText(""));
            JsonNode schema = t.has("inputSchema") ? t.get("inputSchema")
                    : (t.has("parameters") ? t.get("parameters") : t.get("input_schema"));
            def.set("inputSchema", schema != null && schema.isObject()
                    ? schema.deepCopy() : MAPPER.createObjectNode());
        }
        return defs;
    }

    private static ArrayNode discoverSubagentEntries() {
        ArrayNode arr = MAPPER.createArrayNode();
        addSubagentEntry(arr, "kompile", "Kompile native subagent (full Kompile harness on peer)");
        for (String cli : SUBAGENT_CLI_CANDIDATES) {
            if (isExecutableOnPath(cli)) {
                addSubagentEntry(arr, cli, "Peer " + cli + " subagent");
            }
        }
        return arr;
    }

    private static void addSubagentEntry(ArrayNode arr, String agent, String description) {
        ObjectNode node = arr.addObject();
        node.put("id", "subagent/" + agent);
        node.put("modelId", agent);
        node.put("agent", agent);
        node.put("kind", "subagent");
        node.put("remoteProvider", "subagent");
        node.put("vendor", "subagent");
        node.put("providerLabel", "Peer Subagent");
        node.put("authMethod", "native");
        node.put("transport", "peer-subagent");
        node.put("description", description);
        node.put("local", false);
        node.put("serving", true);
    }

    private static void addRoute(
            Map<String, ExposedProviderRoute> routes, String provider, String authMethod, String loginSummary) {
        String normProvider = provider.trim().toLowerCase(Locale.ROOT);
        String normAuth = authMethod == null || authMethod.isBlank()
                ? "api-key" : authMethod.trim().toLowerCase(Locale.ROOT);
        String key = normProvider + ":" + normAuth;
        if (routes.containsKey(key)) return;
        String vendor = SetupWizard.vendorForProvider(normProvider);
        if (vendor == null || vendor.isBlank()) vendor = normProvider;
        String label = ChatProviderRegistry.label(normProvider);
        String transport = ("anthropic".equals(normProvider) && ("oauth".equals(normAuth) || "native".equals(normAuth)))
                ? "claude-code"
                : ("gemini".equals(normProvider) && "native".equals(normAuth))
                ? "agy-cli"
                : ("openai".equals(normProvider) && "oauth".equals(normAuth))
                ? "codex-responses"
                : "provider";
        routes.put(key, new ExposedProviderRoute(
                normProvider, vendor, label, normAuth, transport,
                loginSummary == null ? normAuth : loginSummary));
    }

    private static String mapCredentialProvider(String rawProviderId) {
        String norm = rawProviderId.trim().toLowerCase(Locale.ROOT);
        return switch (norm) {
            case "claude-code", "claude" -> "anthropic";
            case "openai-codex", "codex" -> "openai";
            case "agy", "antigravity", "gemini-code-assist", "google" -> "gemini";
            default -> norm;
        };
    }

    private static String mapCredentialAuthMethod(String rawProviderId, String credType) {
        String normProv = rawProviderId.trim().toLowerCase(Locale.ROOT);
        String normType = credType == null ? "" : credType.trim().toLowerCase(Locale.ROOT);
        if ("claude-code".equals(normProv) || "openai-codex".equals(normProv)
                || "gemini-code-assist".equals(normProv) || "agy".equals(normProv)
                || normType.contains("oauth") || normType.contains("token")) {
            return "oauth";
        }
        return "api-key";
    }

    private static String mapAgentToProvider(String agent) {
        return switch (agent.trim().toLowerCase(Locale.ROOT)) {
            case "claude" -> "anthropic";
            case "codex" -> "openai";
            case "gemini", "agy", "antigravity" -> "gemini";
            case "opencode" -> "opencode";
            case "pi" -> "pi";
            case "qwen" -> "qwen";
            default -> null;
        };
    }

    private static String describeLoginSummary(String authMethod, String identity, String credentialName) {
        StringBuilder sb = new StringBuilder(authMethod);
        if (identity != null && !identity.isBlank()) {
            sb.append(" (").append(identity.trim()).append(")");
        } else if (credentialName != null && !credentialName.isBlank()) {
            sb.append(" (").append(credentialName.trim()).append(")");
        }
        return sb.toString();
    }

    private static String extractThinking(ObjectNode payload) {
        JsonNode t = payload.get("thinking");
        if (t != null && !t.isNull()) {
            if (t.isBoolean()) return t.asBoolean() ? "enabled" : "off";
            return t.asText("").trim();
        }
        JsonNode en = payload.has("enable_thinking") ? payload.get("enable_thinking") : payload.get("enableThinking");
        if (en != null && en.isBoolean()) {
            return en.asBoolean() ? "enabled" : "off";
        }
        return "";
    }

    private static String optText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) return null;
        String val = node.path(field).asText("").trim();
        return val.isEmpty() ? null : val;
    }

    private static boolean isExecutableOnPath(String command) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) return false;
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        for (String dir : pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue;
            Path p = Path.of(dir, command);
            if (Files.isRegularFile(p) && Files.isExecutable(p)) return true;
            if (windows) {
                for (String ext : List.of(".exe", ".cmd", ".bat")) {
                    Path wp = Path.of(dir, command + ext);
                    if (Files.isRegularFile(wp)) return true;
                }
            }
        }
        return false;
    }
}
