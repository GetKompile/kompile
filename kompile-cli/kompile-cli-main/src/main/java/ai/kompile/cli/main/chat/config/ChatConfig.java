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

package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.agent.acp.AgyAccountPolicy;
import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.ClaudeCodeOAuthFlow;
import ai.kompile.cli.main.auth.oauth.CredentialFailure;
import ai.kompile.cli.main.auth.oauth.GeminiCodeAssistOAuthFlow;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.chat.LocalServingRuntimePool;
import ai.kompile.cli.main.chat.TranscriptLogScope;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.agent.SubagentIdleWatchdog;
import ai.kompile.cli.common.routing.KompileService;
import ai.kompile.cli.common.routing.KompileServiceEndpoints;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import ai.kompile.core.agent.AgentProvider;
import ai.kompile.core.agent.CliAgentRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Persisted chat configuration stored under the main Kompile namespace
 * ({@code ~/.kompile/chat-config.json}), with per-session snapshots under
 * {@code ~/.kompile/conversations/<sessionId>.chat-config.json}.
 * Contains standard provider settings, credential references, and passthrough
 * CLI-agent preferences. Curated spin workspaces may supply a read-only
 * {@code managedBySpin} workspace file for local model/role routing.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChatConfig {

    private static final String CONFIG_FILE = "chat-config.json";
    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    @JsonProperty
    private String provider; // kompile, kompile-local, opencode, openai, anthropic, gemini, custom

    /**
     * Legacy/in-memory API key input. It is accepted when reading older config
     * files but is never written back; persisted secrets live in auth.json.
     */
    @JsonProperty(value = "apiKey", access = JsonProperty.Access.WRITE_ONLY)
    private String apiKey;

    @JsonProperty
    private String model;

    /**
     * Optional reasoning effort for standard direct-model chat. A null/blank
     * value leaves the provider's model default unchanged.
     */
    @JsonProperty
    private String thinking;

    /** Explicit opt-in to the selected provider's premium fast mode. */
    @JsonProperty
    private volatile boolean fastMode;

    /**
     * Explicit opt-in to Claude Code ultracode on the claude CLI route. While on,
     * its documented effort value replaces {@link #thinking} on the wire.
     */
    @JsonProperty
    private volatile boolean ultracode;

    @JsonProperty
    private String baseUrl; // null = use provider default

    /** In-memory launch binding; retaining a chat configuration must not pin a loaded model. */
    @JsonIgnore
    private transient LocalServingRuntimePool.Binding localServingBinding;

    /** True when {@link #baseUrl} points at a cross-process persistent local serving daemon managed by Kompile. */
    @JsonIgnore
    private transient boolean localServingManagedUrl;

    /** Optional startup timeout override (seconds) for cold local-model staging/loading; 0 = default (180s). */
    @JsonIgnore
    private transient int localServingStartupTimeoutSeconds;

    /** Selected non-secret authentication route: none, native, oauth, or api-key. */
    @JsonProperty
    private String authenticationMethod;

    /** Session pins are non-secret names in the managed credential store. */
    @JsonProperty
    private Map<String, String> credentialNames = new LinkedHashMap<>();
    @JsonProperty
    private String authenticationScope = "session";
    @JsonIgnore
    private transient Path sessionSettingsPath;
    /** Baseline captured on opening, not persisted: closed chats keep their own pins. */
    @JsonIgnore
    private transient Map<String, CredentialStore.SessionSelection> observedSessionSelections;

    private void observeSessionSelections() throws IOException {
        if (observedSessionSelections == null) {
            observedSessionSelections = CredentialStore.create().sessionSelections();
        }
    }

    /** Poll at request boundaries so auth login in another process reaches this chat. */
    private synchronized void applySessionSelection() throws IOException {
        String key = credentialProvider();
        if (observedSessionSelections == null || key == null) return;
        CredentialStore.SessionSelection selection = CredentialStore.create().sessionSelections().get(key);
        if (selection == null || selection.equals(observedSessionSelections.get(key))) return;
        credentialNames.put(key, selection.credentialName());
        apiKey = null;
        // Resolve the selected account's API-key/OAuth route, not the old one. A
        // Claude Code credential is a setup token and a ChatGPT credential a ChatGPT
        // login, so those stores keep their OAuth route.
        authenticationMethod = isClaudeCliNative() || isOpenAiCodexFormat() ? "oauth" : null;
        // Save only this chat's configuration; never rewrite another session or its model settings.
        if (sessionSettingsPath != null) saveLoadedOrGlobal();
        observedSessionSelections.put(key, selection);
    }

    public String getAuthenticationScope() { return authenticationScope; }
    public void setAuthenticationScope(String scope) {
        if (!"session".equals(scope) && !"global".equals(scope))
            throw new IllegalArgumentException("Authentication scope must be session or global");
        authenticationScope = scope;
    }
    /**
     * The credential-store provider whose named credentials this route selects:
     * the Claude Code route selects {@code claude-code} setup tokens, every other
     * route its own provider's credentials. Set the authentication method before
     * the credential name, since the name is kept per store provider.
     */
    @JsonIgnore
    public String credentialProvider() {
        if (provider == null) return null;
        return isClaudeCliNative() ? ClaudeCodeOAuthFlow.PROVIDER_ID : credentialStoreFor(routeProvider());
    }

    /**
     * The provider id Kompile's own loop on Google Code Assist runs under: the Gemini vendor's
     * stored Google login ({@code gemini} credentials) sent straight to Code Assist, without agy.
     */
    public static final String GEMINI_CODE_ASSIST = "gemini-code-assist";

    /** The credential store a route key's credentials live in: Code Assist uses the Gemini logins. */
    public static String credentialStoreFor(String route) {
        if (route == null) return null;
        String lower = route.toLowerCase(java.util.Locale.ROOT);
        return GEMINI_CODE_ASSIST.equals(lower) ? GeminiCodeAssistOAuthFlow.PROVIDER_ID : lower;
    }

    /** Whether this route is Kompile's loop on Google Code Assist ({@link #GEMINI_CODE_ASSIST}). */
    @JsonIgnore
    public boolean isCodeAssistFormat() {
        return GEMINI_CODE_ASSIST.equalsIgnoreCase(provider);
    }

    /**
     * OpenAI's ChatGPT-login route (the Codex Responses API on a ChatGPT subscription) was
     * once a provider of its own under this id. It is now provider {@code openai} with
     * authentication {@code oauth}, as Anthropic's Claude Code login is {@code anthropic} +
     * {@code oauth}; the id survives only as that route's key: its credential store
     * ({@code kompile auth login openai --oauth}; {@code openai-codex} stays an alias), endpoint
     * and capability tables. Configs,
     * routes and dispatches that still name it are read as {@code openai} + {@code oauth}.
     */
    public static final String OPENAI_SUBSCRIPTION_ROUTE = "openai-codex";

    /** Whether {@code provider} is the retired {@link #OPENAI_SUBSCRIPTION_ROUTE} provider id. */
    public static boolean isLegacyOpenAiSubscriptionProvider(String provider) {
        return provider != null && OPENAI_SUBSCRIPTION_ROUTE.equalsIgnoreCase(provider.trim());
    }

    /** {@code provider} with the retired subscription id folded into {@code openai}. */
    public static String canonicalProvider(String provider) {
        return isLegacyOpenAiSubscriptionProvider(provider) ? "openai" : provider;
    }

    /** The authentication a retired subscription id implies ({@code oauth}); else {@code method}. */
    public static String canonicalAuthenticationMethod(String provider, String method) {
        return isLegacyOpenAiSubscriptionProvider(provider) ? "oauth" : method;
    }

    /**
     * The route key for provider-keyed tables (endpoint, discovery, capabilities, credential
     * store): {@link #OPENAI_SUBSCRIPTION_ROUTE} for OpenAI's ChatGPT login, else the provider.
     */
    public static String routeProvider(String provider, String authenticationMethod) {
        if (isLegacyOpenAiSubscriptionProvider(provider)
                || "openai".equalsIgnoreCase(provider) && "oauth".equalsIgnoreCase(authenticationMethod)) {
            return OPENAI_SUBSCRIPTION_ROUTE;
        }
        return provider;
    }

    @JsonIgnore
    public String routeProvider() {
        return routeProvider(provider, authenticationMethod);
    }

    /** The {@code kompile auth login} arguments that sign a route key in again. */
    public static String loginCommandTarget(String route) {
        if (isLegacyOpenAiSubscriptionProvider(route)) return "openai --oauth";
        return GEMINI_CODE_ASSIST.equalsIgnoreCase(route) ? GeminiCodeAssistOAuthFlow.PROVIDER_ID : route;
    }
    @JsonIgnore
    public String getCredentialName() {
        return "global".equals(authenticationScope) || provider == null ? null
                : credentialNames.get(credentialProvider());
    }
    public void setCredentialName(String name) {
        if (provider == null) throw new IllegalStateException("Select a provider first");
        String key = credentialProvider();
        // An explicit session choice made after a broadcast wins over that broadcast.
        if (observedSessionSelections != null) {
            try {
                observedSessionSelections.put(key, CredentialStore.create().sessionSelections().get(key));
            } catch (IOException e) {
                throw new AuthenticationException(provider, e);
            }
        }
        if (name == null) credentialNames.remove(key); else credentialNames.put(key, name);
        apiKey = null;
    }
    /**
     * Whether this route authenticates with a secret Kompile holds (a stored credential, an
     * inline key or a provider environment variable), as opposed to a login the vendor's own
     * CLI owns (claude/agy/opencode native), an explicit {@code none}, or a local model.
     */
    @JsonIgnore
    public boolean usesKompileCredential() {
        if (provider == null || provider.isBlank()) return false;
        if (isClaudeCliNative() || isAgyCliNative()) return "oauth".equalsIgnoreCase(authenticationMethod);
        if (isOpenCodeNative()) return "api-key".equalsIgnoreCase(authenticationMethod);
        if ("none".equalsIgnoreCase(authenticationMethod) || "native".equalsIgnoreCase(authenticationMethod)
                || isKompileLocalServing() || isKompilePeerServing()) return false;
        ChatProvider registered = ChatProviderRegistry.find(provider);
        return registered == null || !registered.localOnly();
    }

    /**
     * Pin the subagent's own credential: drop every inherited key and pin (the parent's inline
     * key, its pinned names, session broadcasts that would retarget this copy), then select
     * {@code name}, or nothing. With nothing selected and {@link #usesKompileCredential()}, the
     * caller must refuse the route rather than let it fall back to the default login.
     */
    public void pinSubagentCredential(String name) {
        apiKey = null;
        credentialNames = new LinkedHashMap<>();
        observedSessionSelections = null;
        authenticationScope = "session";
        if (name != null && !name.isBlank() && provider != null) credentialNames.put(credentialProvider(), name.trim());
    }

    public void pinActiveCredential() throws IOException {
        pinActiveCredential(System::getenv);
    }

    void pinActiveCredential(java.util.function.Function<String, String> environment) throws IOException {
        if (!"session".equals(authenticationScope) || provider == null || getCredentialName() != null
                || "none".equalsIgnoreCase(authenticationMethod) || "native".equalsIgnoreCase(authenticationMethod)) return;
        CredentialStore store = CredentialStore.create();
        String name = store.defaultCredentialName(credentialProvider());
        if (name == null && !"oauth".equalsIgnoreCase(authenticationMethod)) {
            String variable = getEnvironmentVariable(provider);
            String key = variable == null ? null : environment.apply(variable);
            if (key != null && !key.isBlank()) {
                name = "session-" + java.util.UUID.randomUUID();
                store.putApiKey(provider, name, key, false);
            }
        }
        if (name != null) setCredentialName(name);
    }

    public static Path sessionConfigPath(String sessionId) {
        if (sessionId == null || !sessionId.matches("[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("Invalid conversation id");
        return KompileHome.homeDirectory().toPath().resolve("conversations")
                .resolve(sessionId + ".chat-config.json");
    }

    /** Names the chat session that started this process, e.g. its MCP server. */
    public static final String PARENT_SESSION_ENV = "KOMPILE_PARENT_SESSION_ID";

    /**
     * The saved settings of the chat session this process works for, or null
     * outside one: the session that started it, else the transcript it runs
     * under. Every injected Kompile MCP server adopts its spawning chat's
     * transcript, whichever agent or provider hosts it, so delegated work
     * defaults to that session's route and login on every transport.
     */
    public static ChatConfig loadParentSession() {
        String sessionId = SessionEnvironment.get(PARENT_SESSION_ENV);
        if (sessionId == null || sessionId.isBlank()) sessionId = TranscriptLogScope.currentTranscriptId();
        return loadParentSession(sessionId);
    }

    static ChatConfig loadParentSession(String sessionId) {
        if (sessionId == null || !sessionId.strip().matches("[A-Za-z0-9_-]+")) return null;
        ChatConfig session = loadSession(sessionId.strip());
        // A passthrough session's settings name an external agent, not a chat route.
        return session == null || !session.isValid() || "passthrough".equalsIgnoreCase(session.getChatMode())
                ? null : session;
    }

    public static ChatConfig loadSession(String sessionId) {
        Path path = sessionConfigPath(sessionId);
        if (!Files.exists(path)) return null;
        try {
            ChatConfig config = read(path);
            config.sessionSettingsPath = path;
            config.observeSessionSelections();
            return config;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load session authentication settings", e);
        }
    }

    public void bindSession(String sessionId) throws IOException {
        sessionSettingsPath = sessionConfigPath(sessionId);
        observeSessionSelections();
        // Preserve explicitly supplied keys before pinning an existing account.
        if (apiKey == null || apiKey.isBlank()) pinActiveCredential();
        saveLoadedOrGlobal();
    }

    /** Provider cache preference: none, short, or long. Defaults to extended (long) caching. */
    @JsonProperty
    private String promptCacheRetention =
            ProviderPromptCacheCapabilities.Retention.LONG.wireValue();

    public static final String LOCAL_COMPACTION_MODE_TIERED = "tiered";
    public static final String LOCAL_COMPACTION_MODE_FAST = "fast";

    /** Provider-neutral automatic context compaction policy. */
    @JsonProperty
    private boolean autoCompactEnabled = true;

    /**
     * Compaction mode for {@code kompile-local}: {@code "tiered"} (default: eager zero-LLM tool
     * pruning at ~70%, then bounded-chunk LLM summarization <=55% of ceiling, then deterministic
     * digest fallback) or {@code "fast"} (deterministic pruning + digest only, zero LLM stall).
     */
    @JsonProperty
    private String localCompactionMode = LOCAL_COMPACTION_MODE_TIERED;

    /** Fraction of the active model context at which compaction may begin. */
    @JsonProperty
    private double autoCompactThreshold = 0.85d;

    /** Explicit input headroom; zero derives it from the active model output limit. */
    @JsonProperty
    private int compactionReserveTokens = 0;

    /** Optional provider/model context override; zero uses catalog or local serving metadata. */
    @JsonProperty
    private int contextWindowTokens = 0;

    /** Optional provider/model output override; zero uses catalog or local serving metadata. */
    @JsonProperty
    private int maxOutputTokens = 0;

    @JsonProperty
    private String defaultAgent = "coder";

    @JsonProperty
    private boolean defaultRag = false;

    @JsonProperty
    private boolean defaultMemory = true;

    @JsonProperty
    private String cancelKey = "ESCAPE";

    @JsonProperty
    private String chatMode = "standard"; // "standard" or "passthrough"

    @JsonProperty
    private String passthroughAgent = "claude"; // claude, codex, gemini, qwen, opencode

    @JsonProperty
    private boolean passthroughManaged = true; // true = kompile REPL wraps agent subprocess

    /** Seconds a running subagent may stay silent before the main agent is alerted; zero disables. */
    @JsonProperty
    private int subagentIdleAlertSeconds = SubagentIdleWatchdog.DEFAULT_IDLE_SECONDS;

    /** Set only on curated spin workspaces (credential-free local model/role routing). */
    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String managedBySpin;

    /** Generic Agent Client Protocol (ACP) v1 agent launch configuration (provider = "acp"). */
    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String acpCommand;

    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> acpArgs = new ArrayList<>();

    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> acpEnv = new LinkedHashMap<>();

    @JsonProperty
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String acpPreset;

    @JsonProperty
    private boolean acpExposeClientFs = true;

    @JsonProperty
    private boolean acpExposeClientTerminal = true;

    /**
     * Legacy programmatic one-run judge-policy override. The setup wizard no longer asks
     * an activation question; interactive control lives under {@code /judge}.
     * Transient and never persisted. {@code null} uses project auto-detection.
     */
    @JsonIgnore
    private Boolean enforcementEnabled;

    @JsonIgnore
    private Path loadedFrom;

    public enum Scope {
        PROJECT,
        GLOBAL
    }

    /** A managed credential must not silently fall back to another identity or no auth. */
    public static final class AuthenticationException extends IllegalStateException {
        private final CredentialFailure failure;

        public AuthenticationException(String provider) {
            this(provider, CredentialFailure.reauthRequired(), false, null);
        }

        /** Missing credential, with the vendor's route choices spelled out. */
        public AuthenticationException(String provider, String guidance) {
            this(provider, CredentialFailure.reauthRequired(), false, guidance);
        }

        public AuthenticationException(String provider, IOException cause) {
            this(provider, CredentialFailure.classify(cause), false, null);
        }

        private AuthenticationException(String provider, CredentialFailure failure, boolean afterUnauthorized,
                                        String guidance) {
            // Never retain the original exception: provider bodies and causes may echo tokens.
            // Recovery may fail on local I/O before any token refresh reaches the provider.
            // Guidance states the actual cause; the generic sign-in advice would contradict it.
            super((afterUnauthorized ? "Credential recovery after HTTP 401 failed for "
                    : "Could not prepare credentials for ") + canonicalProvider(provider)
                    + (isLegacyOpenAiSubscriptionProvider(provider) ? " (ChatGPT login)" : "") + ". "
                    + (guidance != null ? guidance
                    : failure.message() + " " + failure.diagnostic()
                    + (failure.kind() == CredentialFailure.Kind.REAUTH_REQUIRED
                    ? " Run `kompile auth login " + loginCommandTarget(provider) + "` to sign in again." : "")), null);
            this.failure = failure;
        }

        public CredentialFailure failure() {
            return failure;
        }
    }

    public ChatConfig() {}

    public ChatConfig(String provider, String apiKey, String model, String baseUrl) {
        setProvider(provider);
        this.apiKey = apiKey;
        this.model = model;
        this.baseUrl = baseUrl;
    }

    /**
     * Isolated in-memory settings for a child conversation. Do not round-trip JSON:
     * credentials and the local serving binding are deliberately not serialized.
     */
    public ChatConfig copy() {
        ChatConfig copy = new ChatConfig(provider, apiKey, model, baseUrl);
        copy.thinking = thinking;
        copy.fastMode = fastMode;
        copy.ultracode = ultracode;
        copy.localServingBinding = localServingBinding;
        copy.localServingManagedUrl = localServingManagedUrl;
        copy.localServingStartupTimeoutSeconds = localServingStartupTimeoutSeconds;
        copy.authenticationMethod = authenticationMethod;
        copy.authenticationScope = authenticationScope;
        copy.credentialNames = new LinkedHashMap<>(credentialNames);
        copy.observedSessionSelections = observedSessionSelections == null ? null
                : new LinkedHashMap<>(observedSessionSelections);
        copy.promptCacheRetention = promptCacheRetention;
        copy.autoCompactEnabled = autoCompactEnabled;
        copy.localCompactionMode = localCompactionMode;
        copy.autoCompactThreshold = autoCompactThreshold;
        copy.compactionReserveTokens = compactionReserveTokens;
        copy.contextWindowTokens = contextWindowTokens;
        copy.maxOutputTokens = maxOutputTokens;
        copy.defaultAgent = defaultAgent;
        copy.defaultRag = defaultRag;
        copy.defaultMemory = defaultMemory;
        copy.cancelKey = cancelKey;
        copy.chatMode = chatMode;
        copy.passthroughAgent = passthroughAgent;
        copy.passthroughManaged = passthroughManaged;
        copy.subagentIdleAlertSeconds = subagentIdleAlertSeconds;
        copy.managedBySpin = managedBySpin;
        copy.acpCommand = acpCommand;
        copy.acpArgs = acpArgs == null ? new ArrayList<>() : new ArrayList<>(acpArgs);
        copy.acpEnv = acpEnv == null ? new LinkedHashMap<>() : new LinkedHashMap<>(acpEnv);
        copy.acpPreset = acpPreset;
        copy.acpExposeClientFs = acpExposeClientFs;
        copy.acpExposeClientTerminal = acpExposeClientTerminal;
        copy.enforcementEnabled = enforcementEnabled;
        copy.loadedFrom = loadedFrom;
        return copy;
    }

    public String getManagedBySpin() { return managedBySpin; }
    public void setManagedBySpin(String managedBySpin) { this.managedBySpin = managedBySpin; }

    @JsonIgnore
    public boolean isManagedBySpin() {
        return managedBySpin != null && !managedBySpin.isBlank();
    }

    // --- Getters/Setters ---

    public String getProvider() { return provider; }
    /** Selecting the retired {@link #OPENAI_SUBSCRIPTION_ROUTE} id selects OpenAI's ChatGPT login. */
    public void setProvider(String provider) {
        if (isLegacyOpenAiSubscriptionProvider(provider)) {
            this.provider = "openai";
            this.authenticationMethod = "oauth";
        } else {
            this.provider = provider;
        }
    }

    /**
     * Read a saved chat configuration, folding the retired subscription provider id into
     * {@code openai} + {@code oauth} whatever order the file lists its fields in.
     */
    public static ChatConfig read(Path path) throws IOException {
        JsonNode tree = MAPPER.readTree(path.toFile());
        if (tree == null || tree.isMissingNode() || tree.isNull()) throw new IOException("Empty chat configuration: " + path);
        if (tree instanceof ObjectNode node && isLegacyOpenAiSubscriptionProvider(node.path("provider").asText(null))) {
            node.put("provider", "openai");
            node.put("authenticationMethod", "oauth");
        }
        return MAPPER.treeToValue(tree, ChatConfig.class);
    }

    /**
     * Resolve request credentials in Pi-compatible priority order: an explicit
     * in-memory value, the managed credential store, then the provider's
     * environment variable. This computed value is never serialized.
     */
    @JsonIgnore
    public String getInlineApiKey() {
        return apiKey;
    }

    /** Copy non-secret credential pinning & scope routing without freezing any resolved secret. */
    public void copyAuthRoutingFrom(ChatConfig source) {
        if (source == null) return;
        this.authenticationScope = source.authenticationScope;
        this.credentialNames = source.credentialNames == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(source.credentialNames);
        this.observedSessionSelections = source.observedSessionSelections == null
                ? null : new LinkedHashMap<>(source.observedSessionSelections);
    }

    /** Non-secret description of how this config authenticates (safe for /judge status & logs). */
    @JsonIgnore
    public String describeAuthRoute() {
        String method = authenticationMethod == null || authenticationMethod.isBlank()
                ? "auto" : authenticationMethod.trim().toLowerCase(Locale.ROOT);
        if ("native".equals(method) || "none".equals(method)) {
            return method;
        }
        String cred = getCredentialName();
        if (cred != null && !cred.isBlank()) {
            return method + ":" + cred + " (" + authenticationScope + ")";
        }
        if (apiKey != null && !apiKey.isBlank()) {
            return method + "(inline)";
        }
        return method + "(" + authenticationScope + "-default)";
    }

    @JsonIgnore
    public String getApiKey() {
        OAuthProviderFlow.RequestAuth auth = resolveRequestAuth();
        return auth == null ? null : auth.token();
    }

    /** Resolve and, when necessary, refresh the provider's request credential. */
    @JsonIgnore
    public OAuthProviderFlow.RequestAuth resolveRequestAuth() {
        // OpenCode's API-key route sends no HTTP request of its own: its key rides
        // the turn transport as per-launch provider options. Resolve the stored
        // key the same way a header provider would, so a saved credential is
        // reused across new sessions instead of re-running the native sign-in.
        boolean openCodeApiKeyRoute = isOpenCodeNative()
                && "api-key".equalsIgnoreCase(authenticationMethod);
        if (!openCodeApiKeyRoute
                && ("none".equalsIgnoreCase(authenticationMethod)
                || "native".equalsIgnoreCase(authenticationMethod)
                // First-party Kompile serving (local or mTLS peer) uses local/mTLS transport,
                // never an API key or OAuth credential store entry.
                || isKompileLocalServing()
                || isKompilePeerServing()
                // The claude CLI route sends no HTTP request: its selected setup
                // token is resolved by resolveClaudeCodeToken() for the claude process.
                || isClaudeCliNative()
                // The agy CLI route sends no HTTP request either: its selected
                // credential is resolved by resolveAgyLogin() for the agy process.
                || isAgyCliNative())) {
            return null;
        }
        try {
            applySessionSelection();
        } catch (IOException e) {
            throw new AuthenticationException(routeProvider(), e);
        }
        // Code Assist runs on a Google login only; a Gemini API key belongs to the Gemini API.
        boolean oauthOnly = ("oauth".equalsIgnoreCase(authenticationMethod) || isCodeAssistFormat())
                && !openCodeApiKeyRoute;
        // Anthropic outside the Claude Code route (returned above) is its API-key
        // route. Anthropic OAuth belongs to Claude Code, so a Kompile-stored
        // Anthropic OAuth token is never sent. With no key this returns null like
        // any keyless provider; DirectLlmClient refuses to send the request.
        boolean anthropicApiKeyRoute = isClaudeCliNativeProvider(provider);
        boolean apiKeyOnly = anthropicApiKeyRoute || openCodeApiKeyRoute
                || "api-key".equalsIgnoreCase(authenticationMethod);
        // An in-memory value is first; on OpenAI's ChatGPT login it is that login's access token,
        // which the route always accepted inline (it was never an API-key route to refuse it on).
        if ((!oauthOnly || isOpenAiCodexFormat()) && apiKey != null && !apiKey.isBlank()) {
            return OAuthProviderFlow.RequestAuth.apiKey(apiKey);
        }
        if (provider == null || provider.isBlank()) {
            return null;
        }
        try {
            String selectedName = getCredentialName();
            if (selectedName == null && "session".equals(authenticationScope)) {
                selectedName = CredentialStore.create().defaultCredentialName(credentialProvider());
            }
            OAuthProviderFlow.RequestAuth stored = OAuthCredentialManager.create().resolve(credentialProvider(),
                    oauthOnly ? "oauth" : apiKeyOnly ? "api_key" : null, selectedName);
            if (stored != null
                    && (!oauthOnly || stored.oauth())
                    && (!apiKeyOnly || !stored.oauth())) {
                return stored;
            }
        } catch (IOException e) {
            throw new AuthenticationException(routeProvider(), e);
        }
        if (oauthOnly || getCredentialName() != null) throw missingCredential(routeProvider(), getCredentialName());
        String environmentName = getEnvironmentVariable(provider);
        String value = environmentName == null ? null : System.getenv(environmentName);
        if (value != null && !value.isBlank()) {
            return OAuthProviderFlow.RequestAuth.apiKey(value);
        }
        return null;
    }

    /**
     * The setup token of the Claude Code credential this chat selected, which the
     * claude process gets as CLAUDE_CODE_OAUTH_TOKEN: the session's pinned
     * credential, else the session default, else the global active one, the same
     * order {@link #resolveRequestAuth()} uses for other vendors. Null on Claude
     * Code's own login or when no setup token is stored. A selected credential
     * that is gone or expired fails closed rather than falling back to another login.
     */
    @JsonIgnore
    public String resolveClaudeCodeToken() {
        if (!isClaudeCliNative() || !"oauth".equalsIgnoreCase(authenticationMethod)) return null;
        try {
            String selectedName = selectedCredentialName();
            OAuthProviderFlow.RequestAuth stored = OAuthCredentialManager.create()
                    .resolve(ClaudeCodeOAuthFlow.PROVIDER_ID, ManagedCredential.OAUTH, selectedName);
            if (stored == null && selectedName != null) {
                throw new AuthenticationException(provider, "Claude Code credential '" + selectedName
                        + "' is not a setup token; choose another with /auth or sign in again");
            }
            return stored == null ? null : stored.token();
        } catch (IOException e) {
            throw new AuthenticationException(provider, e);
        }
    }

    /**
     * The stored Gemini credential the agy process runs on: a Gemini API key, which agy takes
     * as {@code GEMINI_API_KEY}. A Google sign-in is agy's own ({@code kompile auth login agy}),
     * kept by agy the way an editor's ACP client leaves it; a Google login stored in Kompile
     * belongs to Kompile's Code Assist route and is never handed to agy.
     */
    public record AgyLogin(String credentialName, String geminiApiKey) {
        @Override
        public String toString() {
            return "AgyLogin[" + credentialName + ", api key]";
        }
    }

    /** How agy is signed in on {@code login} (null: agy's own sign-in), in {@link AgyAccountPolicy}'s terms. */
    public static AgyAccountPolicy.Login agyPolicyLogin(AgyLogin login) {
        return login == null ? AgyAccountPolicy.Login.OWN_SIGN_IN : AgyAccountPolicy.Login.API_KEY;
    }

    /**
     * Whether agy on {@code login} runs on a personal Google login ({@link AgyAccountPolicy#personalLogin}),
     * with this process's {@code GOOGLE_CLOUD_PROJECT} and Gemini dir, which the agy process inherits.
     */
    public static boolean agyPersonalLogin(AgyLogin login) {
        return AgyAccountPolicy.personalLogin(agyPolicyLogin(login), System.getenv("GOOGLE_CLOUD_PROJECT"),
                AgyAccountPolicy.geminiDir(System.getenv()));
    }

    /**
     * The Gemini API key this chat hands agy: the pinned credential, else the session default,
     * else the global active one, the same order {@link #resolveClaudeCodeToken()} uses. Null
     * runs agy on its own sign-in: {@code native}, no Gemini credential stored, or a stored
     * Google login (that one is Kompile's Code Assist login; agy signs in to Google itself). A
     * selected credential that is gone fails closed rather than falling back to another login.
     */
    @JsonIgnore
    public AgyLogin resolveAgyLogin() {
        if (!isAgyCliNative() || !"oauth".equalsIgnoreCase(authenticationMethod)) return null;
        String store = credentialProvider();
        try {
            String name = agyApiKeyCredentialName();
            if (name == null) return null;
            OAuthProviderFlow.RequestAuth auth = OAuthCredentialManager.create()
                    .resolve(store, ManagedCredential.API_KEY, name);
            if (auth == null || auth.token() == null || auth.token().isBlank()) {
                throw new AuthenticationException(provider, "Gemini API key '" + name
                        + "' cannot be used; choose another with /auth or add it again");
            }
            return new AgyLogin(name, auth.token());
        } catch (IOException e) {
            throw new AuthenticationException(provider, e);
        }
    }

    /**
     * The stored Gemini API key the agy route selects (pinned, else session default, else
     * global active), or null when it selects a Google login or nothing. A pinned name that is
     * not stored fails closed.
     */
    private String agyApiKeyCredentialName() throws IOException {
        String store = credentialProvider();
        String selectedName = selectedCredentialName();
        CredentialStore credentials = CredentialStore.create();
        String name = selectedName != null ? selectedName : credentials.activeCredentialName(store);
        if (name == null) return null;
        ManagedCredential stored = credentials.read(store, name);
        if (stored == null) {
            if (selectedName == null) return null;
            throw new AuthenticationException(provider, "Gemini credential '" + name
                    + "' is not stored; choose another with /auth or sign in again");
        }
        return stored.isApiKey() ? name : null;
    }

    /** The pinned credential, else the session default; null leaves the global active one. */
    private String selectedCredentialName() throws IOException {
        applySessionSelection();
        String selectedName = getCredentialName();
        if (selectedName == null && "session".equals(authenticationScope) && credentialProvider() != null) {
            selectedName = CredentialStore.create().defaultCredentialName(credentialProvider());
        }
        return selectedName;
    }

    /**
     * The stored credential this route sends: pinned, else the session default,
     * else the global active one, in {@link #resolveRequestAuth()}'s order. Null
     * when it sends none: an agent CLI's own login, no authentication, or an
     * inline key. A name only, never the secret.
     */
    @JsonIgnore
    public String effectiveCredentialName() {
        boolean oauthOnly = "oauth".equalsIgnoreCase(authenticationMethod);
        if (credentialProvider() == null || "none".equalsIgnoreCase(authenticationMethod)
                || "native".equalsIgnoreCase(authenticationMethod)
                || !oauthOnly && apiKey != null && !apiKey.isBlank()) return null;
        try {
            // The agy route sends only a stored Gemini API key; on a Google login agy runs on its own.
            if (isAgyCliNative()) return agyApiKeyCredentialName();
            String name = selectedCredentialName();
            return name != null ? name : CredentialStore.create().activeCredentialName(credentialProvider());
        } catch (IOException e) {
            throw new AuthenticationException(provider, e);
        }
    }

    /** {@link #describeLogin()} on the Claude Code route when no setup token applies. */
    public static final String CLAUDE_CODE_OWN_LOGIN = "Claude Code's own login";

    /**
     * What each Anthropic authentication_method runs on, for tool descriptions and
     * failure guidance. oauth and native differ once a setup token is stored:
     * only oauth sends it ({@link #resolveClaudeCodeToken()}).
     */
    public static final String ANTHROPIC_AUTH_ROUTES = "for anthropic, native = " + CLAUDE_CODE_OWN_LOGIN
            + " (`claude auth login`); oauth = the Claude setup token stored in Kompile "
            + "(`kompile auth list claude-code`), or " + CLAUDE_CODE_OWN_LOGIN
            + " when none is stored; api-key = the separate Anthropic API";

    /** {@link #describeLogin()} on the agy route when no stored Gemini credential applies. */
    public static final String AGY_OWN_LOGIN = "agy's own login";

    /** What each Gemini authentication_method runs on, the Gemini twin of {@link #ANTHROPIC_AUTH_ROUTES}. */
    public static final String GEMINI_AUTH_ROUTES = "for gemini, native = " + AGY_OWN_LOGIN
            + " (`kompile auth login agy`); oauth = a Gemini API key stored in Kompile "
            + "(`kompile auth list gemini`) handed to agy as GEMINI_API_KEY, else " + AGY_OWN_LOGIN
            + " (a Google sign-in is always agy's own); api-key = the Gemini API directly";

    /**
     * Which login this route sends, for every provider, for dispatch lines and
     * failures; never the secret.
     */
    @JsonIgnore
    public String describeLogin() {
        String name;
        try {
            name = effectiveCredentialName();
        } catch (RuntimeException e) {
            return "unresolved login (" + e.getMessage() + ")";
        }
        if (name != null) return (isClaudeCliNative() ? "Claude setup token '"
                : isAgyCliNative() ? "stored Gemini API key '" : "stored credential '") + name + "'";
        if (isClaudeCliNative()) return CLAUDE_CODE_OWN_LOGIN;
        if (isAgyCliNative()) return AGY_OWN_LOGIN;
        if (!"oauth".equalsIgnoreCase(authenticationMethod) && apiKey != null && !apiKey.isBlank()) return "inline API key";
        String variable = provider == null ? null : getEnvironmentVariable(provider);
        String value = variable == null ? null : System.getenv(variable);
        return value != null && !value.isBlank() ? "$" + variable : "no credential";
    }

    private static final String ANTHROPIC_ROUTE_GUIDANCE ="The Anthropic API-key route has no API key: "
            + "add one with `kompile auth login anthropic` or set ANTHROPIC_API_KEY. To use your Claude Code "
            + "login instead, choose the Claude Code route (/model, the setup wizard, or --auth oauth).";

    private static final String ANTHROPIC_OAUTH_SIGN_IN_GUIDANCE = "Anthropic credential '%s' is a stored "
            + "OAuth sign-in, which Kompile never sends: a Claude subscription runs through Claude Code. "
            + "Select an Anthropic API key (`kompile auth use anthropic <name>`), or choose the Claude Code "
            + "route (/model, the setup wizard, or --auth oauth).";

    /**
     * The provider's route has no credential. For Anthropic the message names
     * both routes, since its API-key and Claude Code routes share one provider id.
     */
    public static AuthenticationException missingCredential(String provider) {
        return missingCredential(provider, null);
    }

    /** As {@link #missingCredential(String)}, naming a selected credential Kompile never sends. */
    static AuthenticationException missingCredential(String provider, String credentialName) {
        if (!isClaudeCliNativeProvider(provider)) return new AuthenticationException(provider);
        String unusable = unusableCredentialReason(provider, credentialName);
        return new AuthenticationException(provider, unusable != null ? unusable : ANTHROPIC_ROUTE_GUIDANCE);
    }

    /** Whether a stored credential is an Anthropic OAuth sign-in, which Kompile never sends. */
    public static boolean isAnthropicOAuthSignIn(String provider, String credentialType) {
        return isClaudeCliNativeProvider(provider) && ManagedCredential.OAUTH.equals(credentialType);
    }

    /**
     * Why the named stored credential (the active one when null) can never serve
     * a chat request, or null when it can. An Anthropic OAuth sign-in is that case:
     * the Claude subscription belongs to Claude Code, so selecting one must say so
     * instead of reading as a missing API key.
     */
    public static String unusableCredentialReason(String provider, String credentialName) {
        if (!isClaudeCliNativeProvider(provider)) return null;
        try {
            CredentialStore store = CredentialStore.create();
            String name = credentialName != null ? credentialName : store.activeCredentialName(provider);
            if (name == null) return null;
            return store.list(provider).stream()
                    .filter(info -> name.equalsIgnoreCase(info.credentialName())
                            && isAnthropicOAuthSignIn(provider, info.type()))
                    .findFirst()
                    .map(info -> String.format(ANTHROPIC_OAUTH_SIGN_IN_GUIDANCE, info.credentialName()))
                    .orElse(null);
        } catch (IOException unreadable) {
            return null; // Credential resolution reports store failures itself.
        }
    }

    /**
     * Authentication route for a provider switch that carries no explicit choice.
     * Anthropic and Gemini serve two routes under one wire provider, so those
     * routes are never left implicit: the switch lands on the vendor's primary
     * route — the user's Claude Code login for Anthropic, the agy CLI's Google
     * Code Assist login for Gemini (pick the API-key route explicitly to use a
     * key). OpenCode lands on the API key Kompile holds for it when there is one, so
     * its usage can be read per message; without one, OpenCode's own login. Every
     * other provider implies its route by id, so it returns null.
     */
    public static String authenticationMethodAfterProviderSwitch(String provider) {
        if ("kompile-local".equalsIgnoreCase(provider)
                || "kompile-peer".equalsIgnoreCase(provider)
                || ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(provider)) {
            return "none";
        }
        if ("opencode".equalsIgnoreCase(provider)) {
            return activeOpenCodeKeyName() != null ? "api-key" : null;
        }
        return isClaudeCliNativeProvider(provider) || isAgyCliNativeProvider(provider)
                || isLegacyOpenAiSubscriptionProvider(provider)
                || GEMINI_CODE_ASSIST.equalsIgnoreCase(provider) ? "oauth" : null;
    }

    /**
     * The name of the API key Kompile holds as OpenCode's active credential, or null
     * (none stored, the active one is not a key, or the store is unreadable).
     */
    public static String activeOpenCodeKeyName() {
        try {
            CredentialStore store = CredentialStore.create();
            ManagedCredential active = store.read("opencode");
            return active != null && active.isApiKey() ? store.activeCredentialName("opencode") : null;
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    /**
     * Refresh a provider-managed OAuth credential after an HTTP 401. API keys are
     * not retried because resending the same rejected secret cannot recover.
     */
    @JsonIgnore
    public OAuthProviderFlow.RequestAuth refreshRequestAuthAfterUnauthorized(
            OAuthProviderFlow.RequestAuth rejectedAuth) {
        if (rejectedAuth == null || !rejectedAuth.oauth()
                || provider == null || provider.isBlank()) {
            return null;
        }
        try {
            return "session".equals(authenticationScope) && rejectedAuth.credentialName() != null
                    ? OAuthCredentialManager.create().refreshNamedAfterUnauthorized(credentialProvider(), rejectedAuth)
                    : OAuthCredentialManager.create().refreshAfterUnauthorized(credentialProvider(), rejectedAuth);
        } catch (IOException e) {
            throw new AuthenticationException(routeProvider(), CredentialFailure.classify(e), true, null);
        }
    }

    public void setApiKey(String apiKey) { this.apiKey = apiKey; }

    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }

    /**
     * Legacy compatibility accessor. Model catalogs are no longer a source of
     * truth; providers own model discovery and this value is intentionally empty.
     */
    public Map<String, List<String>> getModelCatalog() {
        return Map.of();
    }

    public void setModelCatalog(Map<String, List<String>> modelCatalog) {
        // Kept as a no-op for older config readers. Runtime model discovery is authoritative.
    }

    /** Fetch the provider's current model ids from its live capability endpoint. */
    public List<String> getConfiguredModels(String provider) {
        boolean sameProvider = provider != null && (provider.equalsIgnoreCase(this.provider)
                || provider.equalsIgnoreCase(routeProvider()));
        if (sameProvider) provider = routeProvider();
        if (sameProvider && isClaudeCliNative()) {
            return ModelDiscoveryHttp.discoverClaudeCliResult(this).models().stream()
                    .map(LiveModelDiscovery.Model::id)
                    .toList();
        }
        String discoveryBaseUrl = sameProvider ? getBaseUrl() : null;
        OAuthProviderFlow.RequestAuth discoveryAuth;
        try {
            discoveryAuth = sameProvider ? resolveRequestAuth() : null;
        } catch (AuthenticationException signedOut) {
            // Listing never signs in: without the route's login, discovery reports AUTH_REQUIRED.
            discoveryAuth = null;
        }
        return ModelDiscoveryHttp.discoverResultWithAuth(
                        provider, discoveryAuth, discoveryBaseUrl).models().stream()
                .map(LiveModelDiscovery.Model::id)
                .toList();
    }

    /**
     * Legacy compatibility method. Manual model catalog entries are rejected so
     * the UI cannot bypass provider capability discovery.
     */
    public boolean addModelToCatalog(String provider, String model) {
        return false;
    }

    public String getThinking() { return thinking; }
    public void setThinking(String thinking) { this.thinking = thinking; }

    public boolean isFastMode() { return fastMode; }
    public void setFastMode(boolean fastMode) { this.fastMode = fastMode; }

    @JsonIgnore
    public ProviderFastModeCapabilities fastModeCapabilities() {
        return ProviderFastModeCapabilities.forProvider(routeProvider());
    }

    @JsonIgnore
    public boolean supportsFastMode() {
        return fastModeCapabilities().supports(model);
    }

    /** Apply the preference to any nonblank request model on a supported provider route. */
    public boolean useFastMode(String requestModel) {
        return fastMode && fastModeCapabilities().supports(requestModel);
    }

    public boolean isUltracode() { return ultracode; }
    public void setUltracode(boolean ultracode) { this.ultracode = ultracode; }

    @JsonIgnore
    public ProviderUltracodeCapabilities ultracodeCapabilities() {
        return ProviderUltracodeCapabilities.forProvider(routeProvider());
    }

    /**
     * Route gate only: the claude CLI route with a documented ultracode contract.
     * Per-model eligibility (the required effort level) comes from live discovery
     * when the model is selected.
     */
    @JsonIgnore
    public boolean supportsUltracode() {
        return isClaudeCliNative() && ultracodeCapabilities().declared();
    }

    @JsonIgnore
    public boolean useUltracode() {
        return ultracode && supportsUltracode();
    }

    /** Effort sent on the wire: ultracode's documented value replaces the selected level. */
    @JsonIgnore
    public String effectiveEffort() {
        return useUltracode() ? ultracodeCapabilities().effort() : thinking;
    }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
        this.localServingManagedUrl = false;
    }

    @JsonIgnore
    public boolean isLocalServingManagedUrl() { return localServingManagedUrl; }

    public void setManagedLocalServingUrl(String baseUrl) {
        this.baseUrl = baseUrl;
        this.localServingManagedUrl = baseUrl != null && !baseUrl.isBlank();
    }

    @JsonIgnore
    public LocalServingRuntimePool.Binding getLocalServingBinding() { return localServingBinding; }
    public void setLocalServingBinding(LocalServingRuntimePool.Binding binding) {
        this.localServingBinding = binding;
    }

    @JsonIgnore
    public int getLocalServingStartupTimeoutSeconds() { return localServingStartupTimeoutSeconds; }
    public void setLocalServingStartupTimeoutSeconds(int seconds) {
        this.localServingStartupTimeoutSeconds = Math.max(0, seconds);
    }

    public String getAuthenticationMethod() { return authenticationMethod; }
    public void setAuthenticationMethod(String authenticationMethod) {
        this.authenticationMethod = authenticationMethod;
    }

    public String getPromptCacheRetention() {
        return promptCacheRetention().wireValue();
    }

    public void setPromptCacheRetention(String promptCacheRetention) {
        this.promptCacheRetention = ProviderPromptCacheCapabilities.Retention
                .from(promptCacheRetention).wireValue();
    }

    @JsonIgnore
    public ProviderPromptCacheCapabilities.Retention promptCacheRetention() {
        return ProviderPromptCacheCapabilities.Retention.from(promptCacheRetention);
    }

    @JsonIgnore
    public ProviderPromptCacheCapabilities promptCacheCapabilities() {
        ChatProvider descriptor = ChatProviderRegistry.find(routeProvider());
        return descriptor == null
                ? ProviderPromptCacheCapabilities.forProvider(routeProvider())
                : descriptor.promptCacheCapabilities();
    }

    /** Resolve timeout and retry behavior from the selected provider descriptor. */
    @JsonIgnore
    public ProviderConnectivityPolicy connectivityPolicy() {
        ChatProvider descriptor = ChatProviderRegistry.find(routeProvider());
        return descriptor == null
                ? ProviderConnectivityPolicy.forProvider(routeProvider())
                : descriptor.connectivityPolicy();
    }

    public boolean isAutoCompactEnabled() { return autoCompactEnabled; }
    public void setAutoCompactEnabled(boolean autoCompactEnabled) {
        this.autoCompactEnabled = autoCompactEnabled;
    }

    public String getLocalCompactionMode() {
        return sanitizeLocalCompactionMode(localCompactionMode);
    }
    public void setLocalCompactionMode(String mode) {
        this.localCompactionMode = sanitizeLocalCompactionMode(mode);
    }

    public static String sanitizeLocalCompactionMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return LOCAL_COMPACTION_MODE_TIERED;
        }
        String normalized = mode.trim().toLowerCase(java.util.Locale.ROOT);
        return LOCAL_COMPACTION_MODE_FAST.equals(normalized)
                ? LOCAL_COMPACTION_MODE_FAST
                : LOCAL_COMPACTION_MODE_TIERED;
    }

    public double getAutoCompactThreshold() {
        return sanitizeAutoCompactThreshold(autoCompactThreshold);
    }
    public void setAutoCompactThreshold(double autoCompactThreshold) {
        this.autoCompactThreshold = sanitizeAutoCompactThreshold(autoCompactThreshold);
    }

    public int getCompactionReserveTokens() { return Math.max(0, compactionReserveTokens); }
    public void setCompactionReserveTokens(int compactionReserveTokens) {
        this.compactionReserveTokens = Math.max(0, compactionReserveTokens);
    }

    public int getContextWindowTokens() { return Math.max(0, contextWindowTokens); }
    public void setContextWindowTokens(int contextWindowTokens) {
        this.contextWindowTokens = Math.max(0, contextWindowTokens);
    }

    public int getMaxOutputTokens() { return Math.max(0, maxOutputTokens); }
    public void setMaxOutputTokens(int maxOutputTokens) {
        this.maxOutputTokens = Math.max(0, maxOutputTokens);
    }

    private static double sanitizeAutoCompactThreshold(double threshold) {
        if (!Double.isFinite(threshold)) return 0.85d;
        return Math.max(0.50d, Math.min(0.95d, threshold));
    }

    /**
     * Hot-apply only the live LLM settings from another configuration.
     * Keeping this object identity lets the active direct client, tool registry,
     * and performance harness observe a provider switch without rebuilding the
     * REPL or changing its session/transcript state.
     */
    public void applyLlmSettingsFrom(ChatConfig source) {
        if (source == null) {
            throw new IllegalArgumentException("Source chat configuration is required");
        }
        Map<String, CredentialStore.SessionSelection> selections = source.observedSessionSelections;
        if (selections == null && observedSessionSelections != null) {
            // /setup can supply an unbound config. Keep this open chat subscribed,
            // acknowledging earlier activations in favor of the newly chosen account.
            try {
                selections = CredentialStore.create().sessionSelections();
            } catch (IOException e) {
                throw new AuthenticationException(source.provider, e);
            }
        }
        this.provider = source.provider;
        this.apiKey = source.apiKey;
        this.model = source.model;
        this.thinking = source.thinking;
        this.fastMode = source.useFastMode(source.model);
        this.ultracode = source.useUltracode();
        this.baseUrl = source.baseUrl;
        this.localServingBinding = source.localServingBinding;
        this.localServingManagedUrl = source.localServingManagedUrl;
        this.localServingStartupTimeoutSeconds = source.localServingStartupTimeoutSeconds;
        this.authenticationMethod = source.authenticationMethod;
        this.authenticationScope = source.authenticationScope;
        this.credentialNames = new LinkedHashMap<>(source.credentialNames);
        this.observedSessionSelections = selections == null ? null : new LinkedHashMap<>(selections);
        // These limits describe the selected provider/model. The provider-neutral
        // enable/threshold/reserve policy intentionally remains session-wide.
        this.contextWindowTokens = source.contextWindowTokens;
        this.maxOutputTokens = source.maxOutputTokens;
        this.loadedFrom = source.loadedFrom;
    }

    public String getDefaultAgent() { return defaultAgent; }
    public void setDefaultAgent(String defaultAgent) { this.defaultAgent = defaultAgent; }

    public boolean isDefaultRag() { return defaultRag; }
    public void setDefaultRag(boolean defaultRag) { this.defaultRag = defaultRag; }

    public boolean isDefaultMemory() { return defaultMemory; }
    public void setDefaultMemory(boolean defaultMemory) { this.defaultMemory = defaultMemory; }

    public String getCancelKey() { return cancelKey; }
    public void setCancelKey(String cancelKey) { this.cancelKey = cancelKey; }

    public String getChatMode() { return chatMode; }
    public void setChatMode(String chatMode) { this.chatMode = chatMode; }

    public String getPassthroughAgent() { return passthroughAgent; }
    public void setPassthroughAgent(String passthroughAgent) { this.passthroughAgent = passthroughAgent; }

    public boolean isPassthroughManaged() { return passthroughManaged; }
    public void setPassthroughManaged(boolean passthroughManaged) { this.passthroughManaged = passthroughManaged; }

    public int getSubagentIdleAlertSeconds() { return Math.max(0, subagentIdleAlertSeconds); }
    public void setSubagentIdleAlertSeconds(int subagentIdleAlertSeconds) {
        this.subagentIdleAlertSeconds = Math.max(0, subagentIdleAlertSeconds);
    }

    public Boolean getEnforcementEnabled() { return enforcementEnabled; }
    public void setEnforcementEnabled(Boolean enforcementEnabled) { this.enforcementEnabled = enforcementEnabled; }

    public Path getLoadedFrom() { return loadedFrom; }

    /**
     * Resolve the actual API base URL for the configured provider.
     */
    public String resolveBaseUrl() {
        return resolveBaseUrl(resolveRequestAuth());
    }

    public String resolveBaseUrl(OAuthProviderFlow.RequestAuth auth) {
        if (baseUrl != null && !baseUrl.isBlank()) {
            return baseUrl;
        }
        if (auth != null && auth.baseUrl() != null && !auth.baseUrl().isBlank()) {
            return auth.baseUrl();
        }
        return getDefaultBaseUrl(routeProvider());
    }

    /**
     * Check if this config has enough info to make LLM calls.
     */
    @JsonIgnore
    public boolean isValid() {
        // Passthrough mode doesn't need provider/model/key - the agent handles its own auth
        if ("passthrough".equals(chatMode)) return true;
        if (provider == null || provider.isBlank()) return false;
        // Kompile instance mode doesn't need model or API key.
        if ("kompile".equals(provider)) return true;
        // The native claude CLI has a built-in default model; an explicit pick is
        // optional on the subscription route. Claude Code owns the login: it is
        // verified with `claude auth status` when the route is selected, and the
        // transport fails the turn with the fix when `claude -p` rejects it.
        if (isClaudeCliNative()) return true;
        // The Antigravity (agy) CLI transport for Gemini's OAuth route owns its
        // Google Code Assist login the same way: no HTTP credential ever rides a
        // request, the route verifies the CLI's sign-in outside this check, and
        // the turn fails with the fix when `agy` itself rejects the model.
        if (isAgyCliNative()) return true;
        if (isAcpNative()) {
            return (acpCommand != null && !acpCommand.isBlank())
                    || (acpPreset != null && AcpAgentPresets.find(acpPreset) != null);
        }
        if (model == null || model.isBlank()) return false;
        // First-party Kompile serving (local, browser WebGPU, or mTLS peer) never requires an API key.
        if ("kompile-local".equals(provider)
                || "browser-webgpu".equals(provider)
                || isKompilePeerServing()) {
            return true;
        }
        // Native OpenCode's API-key route still needs a resolvable key; its native route needs none.
        if (isOpenCodeNative()) {
            if ("api-key".equalsIgnoreCase(authenticationMethod)) return hasUsableCredential();
            return true;
        }
        if ("custom".equals(provider)) {
            if (baseUrl == null || baseUrl.isBlank()) return false;
            if ("oauth".equalsIgnoreCase(authenticationMethod)
                    || "native".equalsIgnoreCase(authenticationMethod)) return false;
            if ("api-key".equalsIgnoreCase(authenticationMethod)) {
                return hasUsableCredential();
            }
            return true;
        }
        return hasUsableCredential();
    }

    private boolean hasUsableCredential() {
        try {
            String token = getApiKey();
            return token != null && !token.isBlank();
        } catch (AuthenticationException e) {
            return false; // Configuration validation may offer setup; requests still fail closed.
        }
    }

    /**
     * Whether this provider connects to a kompile-app instance (server mode).
     */
    @JsonIgnore
    public boolean isKompileServer() {
        return "kompile".equals(provider);
    }

    /**
     * Whether this config owns Kompile's first-party serving subprocess.
     */
    @JsonIgnore
    public boolean isKompileLocalServing() {
        return "kompile-local".equals(provider);
    }

    /**
     * Whether this config executes chat inference directly in the user's browser via WebGPU + WASM.
     */
    @JsonIgnore
    public boolean isBrowserWebGpu() {
        return "browser-webgpu".equals(provider);
    }

    /**
     * Whether this config routes chat turns to a paired mTLS peer (local model, remote/subscription
     * provider, or peer subagent).
     */
    @JsonIgnore
    public boolean isKompilePeerServing() {
        return "kompile-peer".equals(provider)
                || ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(provider);
    }

    // --- Static helpers ---

    public static String getDefaultBaseUrl(String provider) {
        if (provider == null) return null;
        if ("kompile".equalsIgnoreCase(provider)) {
            // Server mode talks to /api/agents/chat, which kompile-app-chat owns.
            return KompileServiceEndpoints.resolve(KompileService.CHAT).baseUrl();
        }
        String directUrl = ChatProviderRegistry.defaultBaseUrl(provider);
        if (directUrl != null) {
            return directUrl;
        }
        return new ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry().find(provider)
                .map(ai.kompile.cli.main.auth.oauth.OAuthProviderFlow::defaultBaseUrl)
                .orElse(null);
    }

    public static String[] getDefaultModels(String provider) {
        // Kept only for source compatibility. The wizard and runtime use
        // LiveModelDiscovery; no model id is maintained in application code.
        return new String[0];
    }

    /**
     * Whether this provider uses the Anthropic Messages API format
     * (vs OpenAI Chat Completions format).
     */
    @JsonIgnore
    public boolean isAnthropicFormat() {
        return "anthropic".equals(provider);
    }

    /** Whether this route is OpenAI's ChatGPT login, which speaks the Responses protocol. */
    @JsonIgnore
    public boolean isOpenAiCodexFormat() {
        return OPENAI_SUBSCRIPTION_ROUTE.equals(routeProvider());
    }

    /** Whether this provider uses OpenCode's native server/CLI protocol. */
    @JsonIgnore
    public boolean isOpenCodeNative() {
        return "opencode".equalsIgnoreCase(provider);
    }

    /**
     * Whether the Anthropic vendor runs turns through the native claude CLI
     * (subscription/OAuth route). Same vendor as the direct HTTP route;
     * {@code isAnthropicFormat()} stays false here because the CLI owns the
     * credentials and the wire protocol is Claude Code stream-json, not the
     * Anthropic Messages API. The claude process runs on the chat's selected
     * setup token ({@link #resolveClaudeCodeToken()}, set as CLAUDE_CODE_OAUTH_TOKEN)
     * or on Claude Code's own login; only the
     * separate read-only /usage lookup reads that login's file-store access token,
     * without importing or refreshing it.
     */
    @JsonIgnore
    public boolean isClaudeCliNative() {
        return isClaudeCliNative(provider, authenticationMethod);
    }

    /** Route check for a provider/method pair that is not (yet) a whole config. */
    public static boolean isClaudeCliNative(String provider, String authenticationMethod) {
        return isClaudeCliNativeProvider(provider)
                && ("native".equalsIgnoreCase(authenticationMethod)
                || "oauth".equalsIgnoreCase(authenticationMethod));
    }

    /** Vendor-level check: the Anthropic vendor's OAuth/native route is the claude CLI. */
    @JsonIgnore
    public static boolean isClaudeCliNativeProvider(String provider) {
        return "anthropic".equalsIgnoreCase(provider);
    }

    /**
     * Whether the Gemini vendor runs turns through the Antigravity CLI (agy) on its
     * OAuth/subscription route. Same wire provider as the direct HTTP route;
     * {@code isOpenAiCompatible()} stays false here because the CLI owns the
     * Google Code Assist login (OAuth) and the wire protocol is agy stream-json,
     * not the OpenAI-compatible API. {@code oauth} hands agy the stored Gemini
     * credential ({@link #resolveAgyLogin()}); {@code native}, or {@code oauth} with
     * none stored, runs on agy's own sign-in ({@code kompile auth login agy}).
     */
    @JsonIgnore
    public boolean isAgyCliNative() {
        return isAgyCliNative(provider, authenticationMethod);
    }

    /** Route check for a provider/method pair that is not (yet) a whole config. */
    public static boolean isAgyCliNative(String provider, String authenticationMethod) {
        return isAgyCliNativeProvider(provider)
                && ("native".equalsIgnoreCase(authenticationMethod)
                || "oauth".equalsIgnoreCase(authenticationMethod));
    }

    /** Vendor-level check: the Gemini vendor's OAuth/native route is the agy CLI. */
    @JsonIgnore
    public static boolean isAgyCliNativeProvider(String provider) {
        return "gemini".equalsIgnoreCase(provider);
    }

    /** Whether this provider drives a generic Agent Client Protocol (ACP) v1 agent over stdio. */
    @JsonIgnore
    public boolean isAcpNative() {
        return AcpChatProvider.ID.equalsIgnoreCase(provider);
    }

    public String getAcpCommand() { return acpCommand; }
    public void setAcpCommand(String acpCommand) { this.acpCommand = acpCommand; }

    public List<String> getAcpArgs() { return acpArgs; }
    public void setAcpArgs(List<String> acpArgs) {
        this.acpArgs = acpArgs == null ? new ArrayList<>() : new ArrayList<>(acpArgs);
    }

    public Map<String, String> getAcpEnv() { return acpEnv; }
    public void setAcpEnv(Map<String, String> acpEnv) {
        this.acpEnv = acpEnv == null ? new LinkedHashMap<>() : new LinkedHashMap<>(acpEnv);
    }

    public String getAcpPreset() { return acpPreset; }
    public void setAcpPreset(String acpPreset) { this.acpPreset = acpPreset; }

    public boolean isAcpExposeClientFs() { return acpExposeClientFs; }
    public void setAcpExposeClientFs(boolean acpExposeClientFs) { this.acpExposeClientFs = acpExposeClientFs; }

    public boolean isAcpExposeClientTerminal() { return acpExposeClientTerminal; }
    public void setAcpExposeClientTerminal(boolean acpExposeClientTerminal) {
        this.acpExposeClientTerminal = acpExposeClientTerminal;
    }

    /** Whether this provider uses Pi's native messages protocol. */
    @JsonIgnore
    public boolean isPiMessagesFormat() {
        return "radius".equals(provider);
    }

    /**
     * Whether this provider uses OpenAI-compatible Chat Completions format.
     */
    @JsonIgnore
    public boolean isOpenAiCompatible() {
        return !isOpenCodeNative() && !isClaudeCliNative() && !isAgyCliNative() && !isAcpNative()
                && !isAnthropicFormat() && !isOpenAiCodexFormat() && !isPiMessagesFormat()
                && !isCodeAssistFormat();
    }

    // --- Persistence ---

    public static Path globalConfigPath() {
        return KompileHome.homeDirectory().toPath().resolve(CONFIG_FILE);
    }

    public static Path defaultProjectRoot() {
        return KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize();
    }

    public static Path projectConfigPath(Path projectRoot) {
        Path root = projectRoot != null ? projectRoot : defaultProjectRoot();
        return root.toAbsolutePath().normalize().resolve(".kompile").resolve(CONFIG_FILE);
    }

    public static Path defaultProjectConfigPath() {
        return projectConfigPath(defaultProjectRoot());
    }

    public static Path configPath(Scope scope, Path projectRoot) {
        return globalConfigPath();
    }

    public static Path configPath(Scope scope) {
        return globalConfigPath();
    }

    public static boolean exists() {
        return existsGlobal();
    }

    public static boolean existsGlobal() {
        return Files.exists(globalConfigPath());
    }

    public static boolean existsProject(Path projectRoot) {
        return Files.exists(projectConfigPath(projectRoot));
    }

    public static boolean existsProject() {
        return existsProject(defaultProjectRoot());
    }

    public static ChatConfig load() {
        return loadGlobal();
    }

    public static ChatConfig loadGlobal() {
        return loadFrom(globalConfigPath());
    }

    /**
     * Loads the effective chat configuration. Persisted chat settings live under
     * {@code ~/.kompile/chat-config.json}; legacy non-spin project files are used
     * only as a read-only fallback when no global config exists yet.
     */
    public static ChatConfig loadProject(Path projectRoot) {
        return loadEffective(projectRoot);
    }

    public static ChatConfig loadProject() {
        return loadEffective(defaultProjectRoot());
    }

    public static ChatConfig loadEffective() {
        return loadEffective(defaultProjectRoot());
    }

    public static ChatConfig loadEffective(Path projectRoot) {
        ChatConfig spin = loadSpinManagedProject(projectRoot);
        if (spin != null) {
            return spin;
        }
        ChatConfig global = loadGlobal();
        if (global != null) {
            return global;
        }
        ChatConfig legacy = loadFrom(projectConfigPath(projectRoot));
        if (legacy != null) {
            legacy.loadedFrom = globalConfigPath().toAbsolutePath().normalize();
        }
        return legacy;
    }

    private static ChatConfig loadSpinManagedProject(Path projectRoot) {
        Path path = projectConfigPath(projectRoot);
        if (!Files.exists(path)) {
            return null;
        }
        ChatConfig candidate = loadFrom(path);
        return candidate != null && candidate.isManagedBySpin() ? candidate : null;
    }

    private static ChatConfig loadFrom(Path path) {
        if (!Files.exists(path)) {
            return null;
        }
        try {
            ChatConfig config = read(path);
            config.loadedFrom = path.toAbsolutePath().normalize();
            config.migrateLegacyApiKey(path);
            return config;
        } catch (IOException e) {
            System.err.println("Warning: Could not load chat config: " + e.getMessage());
            return null;
        }
    }

    public void save() throws IOException {
        saveGlobal();
    }

    /** Persist to this session's snapshot when bound, or to global {@code ~/.kompile/chat-config.json}. */
    public void saveLoadedOrGlobal() throws IOException {
        if (sessionSettingsPath != null) {
            if (apiKey != null && !apiKey.isBlank() && provider != null) {
                if ("global".equals(authenticationScope)) {
                    CredentialStore.create().putApiKey(provider, apiKey);
                    apiKey = null;
                } else {
                    String name = "session-" + java.util.UUID.randomUUID();
                    CredentialStore.create().putApiKey(provider, name, apiKey, false);
                    setCredentialName(name);
                }
            }
            Files.createDirectories(sessionSettingsPath.getParent());
            Path temporary = Files.createTempFile(sessionSettingsPath.getParent(), ".chat-config-", ".tmp");
            try {
                MAPPER.writeValue(temporary.toFile(), this);
                try {
                    Files.move(temporary, sessionSettingsPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(temporary, sessionSettingsPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } finally { Files.deleteIfExists(temporary); }
        } else {
            saveGlobal();
        }
    }

    public void saveGlobal() throws IOException {
        saveTo(globalConfigPath());
    }

    /** Collapsed under the main Kompile namespace ({@code ~/.kompile/chat-config.json}). */
    public void saveProject(Path projectRoot) throws IOException {
        saveGlobal();
    }

    /** Collapsed under the main Kompile namespace ({@code ~/.kompile/chat-config.json}). */
    public void save(Scope scope, Path projectRoot) throws IOException {
        saveGlobal();
    }

    private void saveTo(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        String transientApiKey = apiKey;
        if (transientApiKey != null && !transientApiKey.isBlank()
                && provider != null && !provider.isBlank()) {
            CredentialStore.create().putApiKey(provider, transientApiKey);
            apiKey = null;
        }
        String priorManagedBySpin = managedBySpin;
        boolean writingGlobal = path.toAbsolutePath().normalize()
                .equals(globalConfigPath().toAbsolutePath().normalize());
        if (writingGlobal && priorManagedBySpin != null) {
            managedBySpin = null;
        }
        try {
            MAPPER.writeValue(path.toFile(), this);
            loadedFrom = path.toAbsolutePath().normalize();
        } catch (IOException e) {
            apiKey = transientApiKey;
            throw e;
        } finally {
            if (writingGlobal && priorManagedBySpin != null) {
                managedBySpin = priorManagedBySpin;
            }
        }
    }

    /**
     * Import a plaintext API key from an older chat-config.json into the private
     * managed store and scrub it from the original config file.
     */
    private void migrateLegacyApiKey(Path path) {
        if (apiKey == null || apiKey.isBlank() || provider == null || provider.isBlank()) {
            return;
        }
        String legacyApiKey = apiKey;
        try {
            CredentialStore.create().putApiKey(provider, legacyApiKey);
            apiKey = null;
            MAPPER.writeValue(path.toFile(), this);
        } catch (IOException e) {
            apiKey = legacyApiKey;
            System.err.println("Warning: Could not migrate legacy API key from "
                    + path + " to managed credential storage: " + e.getMessage());
        }
    }

    /**
     * Load config, falling back to environment variables if no config file.
     */
    public static ChatConfig loadOrFromEnv() {
        return loadOrFromEnv(defaultProjectRoot());
    }

    public static ChatConfig loadOrFromEnv(Path projectRoot) {
        ChatConfig config = loadEffective(projectRoot);
        if (config != null) {
            return config;
        }
        return fromEnv();
    }

    public static ChatConfig loadGlobalOrFromEnv() {
        ChatConfig config = loadGlobal();
        if (config != null) {
            return config;
        }
        return fromEnv();
    }

    private static String getEnvironmentVariable(String provider) {
        return ChatProviderRegistry.environmentVariable(provider);
    }

    private static ChatConfig fromEnv() {
        for (ChatProvider provider : ChatProviderRegistry.directProviders()) {
            String envVar = provider.environmentVariable();
            if (envVar == null || envVar.isBlank()) {
                continue;
            }
            String key = System.getenv(envVar);
            if (key == null || key.isBlank()) {
                continue;
            }
            List<LiveModelDiscovery.Model> models = ModelDiscoveryHttp
                    .discoverResult(provider.id(), key, null).models();
            if (models.isEmpty()) {
                continue;
            }
            ChatConfig config = new ChatConfig(provider.id(), key, models.get(0).id(), null);
            return config.isValid() ? config : null;
        }
        return null;
    }

    /** Compatibility view backed by the runtime provider registries. */
    public static final Map<String, String> PROVIDERS = loadProviderDescriptions();

    /** Compatibility ordering backed by the same runtime provider registry. */
    public static final String[] PROVIDER_ORDER = PROVIDERS.keySet().toArray(String[]::new);

    private static Map<String, String> loadProviderDescriptions() {
        Map<String, String> descriptions = new LinkedHashMap<>();
        descriptions.put("kompile", "Kompile instance");
        descriptions.put("kompile-local", "Kompile local model");
        descriptions.put("browser-webgpu", "Browser WebGPU");
        descriptions.put("kompile-peer", "Kompile peer model");
        descriptions.put("custom", "OpenAI-compatible endpoint");
        descriptions.putAll(ChatProviderRegistry.descriptions());
        new ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry().flows().forEach(flow -> {
            descriptions.putIfAbsent(flow.providerId(), flow.displayName());
            descriptions.putIfAbsent(flow.userFacingProviderId(), flow.displayName());
        });
        return java.util.Collections.unmodifiableMap(descriptions);
    }

    // Available passthrough agents. General-purpose agents come from CliAgentRegistry.
    // DeepSeek Harness is intentionally scoped to this surface: its shipped headless
    // profile is one-shot and is not compatible with every persistent registry consumer.
    // Computed lazily to avoid baking empty results into native image heap at build time.
    public static Map<String, String> getPassthroughAgents() {
        Map<String, String> agents = new LinkedHashMap<>();
        for (AgentProvider p : CliAgentRegistry.loadAll()) {
            String label = p.getDisplayName();
            if (p.getModelListCommand() != null && !p.getModelListCommand().isEmpty()) {
                label += " (requires installed '" + p.getCommand() + "' CLI)";
            }
            agents.put(p.getCommand(), label);
        }
        agents.putIfAbsent("dsh",
                "DeepSeek Harness (developer preview; managed one-shot; requires installed 'dsh' CLI)");
        return agents;
    }

    public static List<String> getPassthroughAgentOrder() {
        return new ArrayList<>(getPassthroughAgents().keySet());
    }

    public static boolean isValidPassthroughAgent(String agent) {
        return getPassthroughAgents().containsKey(agent.toLowerCase());
    }

    @Override
    public String toString() {
        return "ChatConfig{provider=" + provider +
                ", model=" + model +
                ", baseUrl=" + (baseUrl != null ? baseUrl : "(default)") +
                ", hasApiKey=" + (apiKey != null && !apiKey.isBlank()) + "}";
    }
}
