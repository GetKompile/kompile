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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.harness;

import ai.kompile.cli.main.chat.config.ChatConfig;

import ai.kompile.cli.main.chat.config.AttachmentInput;
import ai.kompile.cli.main.chat.config.ConnectivityEvent;
import ai.kompile.cli.main.chat.config.FailureKind;
import ai.kompile.cli.main.chat.config.ProviderActivityListener;
import ai.kompile.cli.main.chat.config.ReplayedToolCallInput;
import ai.kompile.cli.main.chat.config.TokenCountResult;
import ai.kompile.cli.main.chat.config.ToolCallOutput;
import ai.kompile.cli.main.chat.config.ToolCallResultInput;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.JudgeDefaults;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Factory that builds the appropriate {@link JudgeBackend} based on
 * {@link HarnessConfig#getJudgeMode()}.
 * <p>
 * Resolution order for <b>auto</b> (default):
 * <ol>
 *   <li>CLI agent — use an installed CLI agent (claude, codex, gemini, etc.)
 *       which is already authenticated through its own login flow</li>
 *   <li>kompile staging — if kompile-model-staging is running on port 8090</li>
 *   <li>local — in-process SameDiff inference if samediff-llm is on classpath</li>
 *   <li>remote — dedicated judge provider or chat-config fallback (API-based)</li>
 * </ol>
 * <p>
 * Explicit modes: {@code cli}, {@code remote}, {@code local}, {@code auto-server}.
 */
public class JudgeBackendFactory {

    private static final JudgeBackend GLOBALLY_DISABLED = new JudgeBackend() {
        @Override
        public String generate(String userPrompt, String systemPrompt) {
            throw new IllegalStateException("Judge is disabled by the global judge setting");
        }

        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public String describe() {
            return "disabled(global)";
        }
    };

    /**
     * Build a judge backend for the main chat loop (has access to main chat's LLM client).
     */
    public static JudgeBackend create(DirectLlmClient mainChatClient, HarnessConfig config,
                                       ObjectMapper objectMapper) {
        if (!config.isJudgeGlobalEnabled()) {
            return GLOBALLY_DISABLED;
        }
        Path workingDirectory = mainChatClient == null ? null : mainChatClient.getWorkingDirectory();
        String mode = config.getJudgeMode();
        if (mode == null) mode = "auto";

        JudgeBackend primary = switch (mode.toLowerCase()) {
            case "cli" -> new CliJudgeBackend(config.getJudgeModel(), workingDirectory);
            case "remote" -> createRemote(mainChatClient, config, objectMapper, workingDirectory);
            case "local" -> createLocal(config);
            case "auto-server" -> createAutoServer(config, objectMapper, workingDirectory);
            default -> createAuto(mainChatClient, config, objectMapper, workingDirectory);
        };
        return withResilience(
                primary, config, objectMapper,
                mainChatClient == null ? null : mainChatClient.getChatConfig(), workingDirectory);
    }

    /**
     * Build a judge backend for headless/MCP mode (no main chat client available).
     * Uses the same auto resolution as the main chat loop.
     */
    public static JudgeBackend create(HarnessConfig config, ObjectMapper objectMapper) {
        return create(config, objectMapper, null);
    }

    /** Build a headless judge using the owning project's profiles and chat configuration. */
    public static JudgeBackend create(HarnessConfig config, ObjectMapper objectMapper, Path workingDirectory) {
        if (!config.isJudgeGlobalEnabled()) {
            return GLOBALLY_DISABLED;
        }
        DirectLlmClient fallbackClient = null;
        ChatConfig fallbackChatConfig = null;
        if ((config.getJudgeProvider() == null || config.getJudgeProvider().isBlank())) {
            ChatConfig chatConfig = ChatConfig.loadOrFromEnv(workingDirectory);
            if (chatConfig != null && chatConfig.isValid()) {
                fallbackClient = createDirectJudgeClient(
                        chatConfig, null, null, config.getJudgeModel(), null,
                        config.getJudgeEffort(), objectMapper, workingDirectory);
                fallbackChatConfig = fallbackClient == null
                        ? null : fallbackClient.getChatConfig();
            }
        }

        String mode = config.getJudgeMode();
        if (mode == null) mode = "auto";

        JudgeBackend primary;
        try {
            primary = switch (mode.toLowerCase()) {
                case "cli" -> new CliJudgeBackend(config.getJudgeModel(), workingDirectory);
                case "remote" -> createRemote(fallbackClient, config, objectMapper, workingDirectory);
                case "local" -> createLocal(config);
                case "auto-server" -> createAutoServer(config, objectMapper, workingDirectory);
                default -> createAuto(fallbackClient, config, objectMapper, workingDirectory);
            };
        } finally {
            // createRemote clones the route into an owned low-latency judge client. The temporary
            // headless fallback is never retained by the selected backend.
            if (fallbackClient != null) {
                fallbackClient.close();
            }
        }
        return withResilience(
                primary, config, objectMapper,
                fallbackChatConfig, workingDirectory);
    }

    /**
     * Wrap a resolved judge backend with model-swap + per-call-deadline resilience. Backups are
     * built from {@link HarnessConfig#getJudgeSwapCandidates()} when a dedicated judge client can
     * be constructed (i.e. a judge provider/key is configured). The wrapper is added whenever a
     * deadline is set or backups exist, so all judge paths (chat, enforcer, MCP) get it.
     */
    public static JudgeBackend withResilience(JudgeBackend primary, HarnessConfig config,
                                              ObjectMapper objectMapper) {
        return withResilience(primary, config, objectMapper, null, null);
    }

    /** Apply resilience with the effective chat route available for inherited backup models. */
    public static JudgeBackend withResilience(
            JudgeBackend primary, HarnessConfig config, ObjectMapper objectMapper,
            ChatConfig fallbackChatConfig, Path workingDirectory) {
        if (primary == null) {
            return null;
        }
        long deadlineMs = deadlineMs(primary, config);
        long cooldownMs = config.getRateLimitCooldownMs();
        List<JudgeBackend> backups = new ArrayList<>();
        List<String> candidates = config.getJudgeSwapCandidates();
        List<String> validCandidates = candidates == null ? List.of() : candidates.stream()
                .filter(model -> model != null && !model.isBlank())
                .map(String::trim)
                .toList();
        if (!validCandidates.isEmpty()) {
            DirectLlmClient judgeClient = buildDedicatedJudgeClient(config, objectMapper, workingDirectory);
            if (judgeClient == null && fallbackChatConfig != null) {
                judgeClient = createDirectJudgeClient(
                        fallbackChatConfig, config.getJudgeProvider(), config.getJudgeApiKey(),
                        config.getJudgeModel(), config.getJudgeBaseUrl(), config.getJudgeEffort(),
                        objectMapper, workingDirectory);
            }
            if (judgeClient != null) {
                try {
                    for (String model : validCandidates) {
                        DirectLlmClient backup = createDirectJudgeClient(judgeClient.getChatConfig(),
                                null, null, model, null, config.getJudgeEffort(),
                                objectMapper, workingDirectory);
                        if (backup != null) {
                            backups.add(new RemoteJudgeBackend(backup, null, backup.getConfiguredProvider()));
                        }
                    }
                } finally {
                    judgeClient.close();
                }
            }
        }
        if (deadlineMs <= 0 && backups.isEmpty()) {
            return primary; // nothing to add
        }
        return new ResilientJudgeBackend(primary, backups, deadlineMs, cooldownMs);
    }

    /**
     * The per-call deadline for {@code backend}. A backend that starts a provider CLI process
     * for each request pays the process start inside its deadline, so it gets
     * {@link HarnessConfig#getJudgeProcessDeadlineMs()} when that is set. A disabled deadline
     * ({@link HarnessConfig#getJudgeDeadlineMs()} of 0) stays disabled.
     */
    static long deadlineMs(JudgeBackend backend, HarnessConfig config) {
        long deadlineMs = config.getJudgeDeadlineMs();
        long processDeadlineMs = config.getJudgeProcessDeadlineMs();
        return deadlineMs > 0 && processDeadlineMs > 0 && backend.startsProviderProcess()
                ? processDeadlineMs : deadlineMs;
    }

    /**
     * Auto mode: CLI agents first (already authenticated), then kompile staging,
     * then local SameDiff, then remote API as last resort.
     */
    private static JudgeBackend createAuto(DirectLlmClient mainChatClient,
                                            HarnessConfig config, ObjectMapper objectMapper, Path workingDirectory) {
        // 1. CLI agents — pre-authenticated, no config needed, always prefer these
        if (CliJudgeBackend.anyAgentAvailable()) {
            return new CliJudgeBackend(null, workingDirectory); // auto-detect best available
        }

        // 2. Kompile staging server — our own inference platform
        ServerJudgeBackend kompileBackend = new ServerJudgeBackend(
                config.getJudgeModel(), config.getJudgeServerPort(), objectMapper, workingDirectory);
        if (kompileBackend.isAvailable()) {
            return kompileBackend;
        }

        // 3. Local SameDiff inference (if samediff-llm is on classpath)
        if (LocalJudgeBackend.checkClassesAvailable()) {
            JudgeBackend local = createLocal(config);
            if (local.isAvailable()) {
                return local;
            }
        }

        // 4. Remote API (dedicated judge provider or chat-config fallback)
        JudgeBackend remote = createRemote(mainChatClient, config, objectMapper, workingDirectory);
        if (remote != null && remote.isAvailable()) {
            return remote;
        }

        // Nothing available
        return new CliJudgeBackend(null, workingDirectory); // will report isAvailable=false
    }

    private static JudgeBackend createRemote(DirectLlmClient mainChatClient,
                                              HarnessConfig config, ObjectMapper objectMapper, Path workingDirectory) {
        // Try dedicated judge client first
        DirectLlmClient judgeClient = buildDedicatedJudgeClient(config, objectMapper, workingDirectory);
        if (judgeClient != null) {
            return new RemoteJudgeBackend(judgeClient, null, config.getJudgeProvider());
        }

        // Fall back to an isolated copy of the main chat route. Judge verdicts must not inherit
        // main-chat history, high reasoning effort, or its multi-attempt retry budget.
        if (mainChatClient != null) {
            DirectLlmClient isolated = createDirectJudgeClient(
                    mainChatClient.getChatConfig(), config.getJudgeProvider(),
                    config.getJudgeApiKey(), config.getJudgeModel(), config.getJudgeBaseUrl(),
                    config.getJudgeEffort(), objectMapper, workingDirectory);
            if (isolated != null) {
                return new RemoteJudgeBackend(isolated, null, "main-chat");
            }
        }

        return null;
    }

    private static JudgeBackend createLocal(HarnessConfig config) {
        return new LocalJudgeBackend(config.getJudgeLocalModel(), config.getJudgeLocalQuant());
    }

    private static JudgeBackend createAutoServer(HarnessConfig config, ObjectMapper objectMapper, Path workingDirectory) {
        // kompile-model-staging is the only auto-server backend; any other configured type fails closed.
        String serverType = config.getJudgeServerType();
        if (serverType != null && !serverType.isBlank() && !"kompile".equalsIgnoreCase(serverType.trim())) {
            return unsupportedServerType(serverType.trim());
        }
        return new ServerJudgeBackend(
                config.getJudgeModel(), config.getJudgeServerPort(), objectMapper, workingDirectory);
    }

    private static JudgeBackend unsupportedServerType(String serverType) {
        String reason = "Judge server type '" + serverType + "' is not supported; auto-server uses "
                + "kompile-model-staging. Remove judgeServerType or set it to kompile.";
        return new JudgeBackend() {
            @Override
            public String generate(String userPrompt, String systemPrompt) {
                throw new IllegalStateException(reason);
            }

            @Override
            public boolean isAvailable() {
                return false;
            }

            @Override
            public String failureReason() {
                return reason;
            }

            @Override
            public String describe() {
                return "unsupported(judgeServerType=" + serverType + ")";
            }
        };
    }

    /**
     * Build a dedicated DirectLlmClient for judge calls when the judge provider
     * is explicitly configured with its own credentials.
     */
    private static DirectLlmClient buildDedicatedJudgeClient(HarnessConfig config,
                                                               ObjectMapper objectMapper, Path workingDirectory) {
        String provider = config.getJudgeProvider();
        if (provider == null || provider.isBlank()) return null;

        String explicitApiKey = config.getJudgeApiKey();
        if (explicitApiKey != null && explicitApiKey.isBlank()) explicitApiKey = null;
        String model = JudgeDefaults.resolve(provider, workingDirectory, config.getJudgeModel(), null).model();
        ChatConfig judgeConfig = new ChatConfig(provider, explicitApiKey, model, config.getJudgeBaseUrl());
        if (config.getJudgeCredentialName() != null && !config.getJudgeCredentialName().isBlank()) {
            judgeConfig.setCredentialName(config.getJudgeCredentialName().trim());
        }
        OAuthProviderFlow.RequestAuth requestAuth = judgeConfig.resolveRequestAuth();
        if ((requestAuth == null || requestAuth.token() == null || requestAuth.token().isBlank())
                && explicitApiKey == null) {
            String envKey = resolveApiKeyFromEnv(provider);
            if (envKey != null && !envKey.isBlank()) {
                judgeConfig = new ChatConfig(provider, envKey, model, config.getJudgeBaseUrl());
                requestAuth = judgeConfig.resolveRequestAuth();
            }
        }
        if ((requestAuth == null || requestAuth.token() == null || requestAuth.token().isBlank())
                && !"custom".equalsIgnoreCase(provider)
                && !"kompile".equalsIgnoreCase(provider)) {
            return null;
        }
        if (model == null || model.isBlank()) {
            model = judgeConfig.getConfiguredModels(provider).stream().findFirst().orElse(null);
        }
        if (model == null || model.isBlank()) return null;
        judgeConfig.setModel(model);
        judgeConfig.setThinking(JudgeDefaults.resolve(provider, workingDirectory, model, null).thinking());
        return newJudgeClient(judgeConfig, config.getJudgeEffort(), objectMapper, workingDirectory);
    }

    /**
     * Build a private direct-provider client for a judge lane that asks for no particular
     * effort beyond the judge selection's; see
     * {@link #createDirectJudgeClient(ChatConfig, String, String, String, String, String, ObjectMapper, Path)}.
     */
    public static DirectLlmClient createDirectJudgeClient(
            ChatConfig baseChatConfig,
            String providerOverride,
            String apiKeyOverride,
            String modelOverride,
            String baseUrlOverride,
            ObjectMapper objectMapper,
            Path workingDirectory) {
        return createDirectJudgeClient(baseChatConfig, providerOverride, apiKeyOverride,
                modelOverride, baseUrlOverride, null, objectMapper, workingDirectory);
    }

    /**
     * Build a private direct-provider client for a judge lane. It preserves the selected
     * provider's authentication route without sharing mutable chat configuration, disables an
     * inherited reasoning override in favor of supported low effort, and uses one provider
     * attempt beneath the judge deadline. On a provider CLI route (Claude Code) the judge runs
     * with no tools and no MCP servers, and asks for {@code preferredEffort}
     * ({@link HarnessConfig#getJudgeEffort()}) where the route offers that level and the judge
     * selection sets no effort.
     */
    public static DirectLlmClient createDirectJudgeClient(
            ChatConfig baseChatConfig,
            String providerOverride,
            String apiKeyOverride,
            String modelOverride,
            String baseUrlOverride,
            String preferredEffort,
            ObjectMapper objectMapper,
            Path workingDirectory) {
        if (baseChatConfig == null) {
            return null;
        }
        String provider = providerOverride == null || providerOverride.isBlank()
                ? baseChatConfig.getProvider() : providerOverride.trim();
        // OpenAI's retired ChatGPT provider id names that login: openai + oauth.
        boolean subscription = ChatConfig.isLegacyOpenAiSubscriptionProvider(provider);
        if (subscription) provider = ChatConfig.canonicalProvider(provider);
        boolean sameProvider = baseChatConfig.getProvider() != null
                && provider != null && provider.equalsIgnoreCase(baseChatConfig.getProvider())
                && (!subscription || baseChatConfig.isOpenAiCodexFormat());
        // The ChatGPT login keeps its route (and its thinking defaults) even with an inline token.
        boolean chatGptRoute = subscription || sameProvider && baseChatConfig.isOpenAiCodexFormat();
        JudgeDefaults.Selection selection = JudgeDefaults.resolve(
                chatGptRoute ? ChatConfig.OPENAI_SUBSCRIPTION_ROUTE : provider, workingDirectory, modelOverride,
                sameProvider ? baseChatConfig.getModel() : null);
        String model = selection.model();
        if (provider == null || provider.isBlank() || model == null || model.isBlank()) {
            return null;
        }
        String apiKey = apiKeyOverride == null || apiKeyOverride.isBlank()
                ? null : apiKeyOverride;
        String authenticationMethod = null;
        if (apiKey != null) {
            authenticationMethod = chatGptRoute ? "oauth" : "api-key";
        } else if (sameProvider) {
            authenticationMethod = baseChatConfig.getAuthenticationMethod();
            // Copy only an explicit inline key (legacy/tests); never freeze a CredentialStore
            // secret inline, so OAuth refreshes and credential switches take effect live.
            String inlineKey = baseChatConfig.getInlineApiKey();
            if (inlineKey != null && !inlineKey.isBlank()) {
                apiKey = inlineKey;
                if (!chatGptRoute && (authenticationMethod == null || authenticationMethod.isBlank())) {
                    authenticationMethod = "api-key";
                }
            }
        } else if (subscription) {
            authenticationMethod = "oauth";
        }

        String baseUrl = baseUrlOverride == null || baseUrlOverride.isBlank()
                ? (sameProvider ? baseChatConfig.getBaseUrl() : null) : baseUrlOverride;
        ChatConfig judgeConfig = new ChatConfig(provider, apiKey, model, baseUrl);
        judgeConfig.copyAuthRoutingFrom(baseChatConfig);
        judgeConfig.setAuthenticationMethod(authenticationMethod);
        judgeConfig.setPromptCacheRetention(baseChatConfig.getPromptCacheRetention());
        if (sameProvider && judgeConfig.isKompileLocalServing()
                && baseChatConfig.getLocalServingBinding() != null
                && java.util.Objects.equals(baseUrl, baseChatConfig.getBaseUrl())) {
            // Copy the restart route, not just a port that may disappear during idle eviction.
            judgeConfig.setLocalServingBinding(
                    baseChatConfig.getLocalServingBinding().forChatConfig(judgeConfig));
        }
        judgeConfig.setThinking(selection.thinking());
        return newJudgeClient(judgeConfig, preferredEffort, objectMapper, workingDirectory);
    }

    /**
     * A judge client makes one provider attempt beneath the judge deadline and answers from
     * its prompt: a provider CLI route runs it with no tools and no MCP servers.
     */
    private static DirectLlmClient newJudgeClient(ChatConfig judgeConfig, String preferredEffort,
                                                  ObjectMapper objectMapper, Path workingDirectory) {
        DirectLlmClient client = DirectLlmClient.withConnectivityPolicy(
                judgeConfig, objectMapper,
                judgeConfig.connectivityPolicy().withMaxAttempts(1), workingDirectory);
        client.runToolFree(false, preferredEffort);
        return client;
    }

    private static String resolveApiKeyFromEnv(String provider) {
        String environmentVariable = ChatProviderRegistry.environmentVariable(provider);
        return environmentVariable == null ? null : System.getenv(environmentVariable);
    }
}
