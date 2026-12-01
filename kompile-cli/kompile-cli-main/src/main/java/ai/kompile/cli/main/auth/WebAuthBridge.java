/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.oauth.OAuthCredentialManager;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow;
import ai.kompile.cli.main.auth.oauth.OAuthProviderRegistry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.ChatProvider;
import ai.kompile.cli.main.chat.config.ChatProviderRegistry;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Structured JSON / NDJSON frontend bridge for {@code kompile auth}.
 *
 * <p>Keeps all authentication logic, credential persistence, native CLI sign-in, and OAuth
 * flows inside {@code kompile-cli-main} so the web harness stays a pure client with zero
 * duplicated auth implementation and never handles secret values in status responses.</p>
 */
public final class WebAuthBridge {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private WebAuthBridge() {
    }

    /** Probe interface for tests to avoid spawning real agy/claude binaries. */
    interface NativeProbes {
        NativeCliAuth.AgyAccountState agyState();
        AgyNativeLogin.Accounts agyAccounts();
        LiveModelDiscovery.ClaudeCodeLogin claudeLogin();
        AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction);

        static NativeProbes live() {
            return new NativeProbes() {
                @Override
                public NativeCliAuth.AgyAccountState agyState() {
                    return NativeCliAuth.agyState("agy");
                }

                @Override
                public AgyNativeLogin.Accounts agyAccounts() {
                    return NativeCliAuth.agyAccounts();
                }

                @Override
                public LiveModelDiscovery.ClaudeCodeLogin claudeLogin() {
                    return LiveModelDiscovery.claudeCodeLogin();
                }

                @Override
                public AgyNativeLogin.Result loginAgy(OAuthProviderFlow.Interaction interaction) {
                    return NativeCliAuth.loginAgyOwn("agy", interaction);
                }
            };
        }
    }

    /** CLI entry point for {@code kompile auth --web-status}. */
    static int runWebStatus() {
        try {
            ObjectNode status = buildStatus(
                    CredentialStore.create(),
                    new OAuthProviderRegistry(),
                    NativeProbes.live());
            System.out.println(MAPPER.writeValueAsString(status));
            return 0;
        } catch (Exception e) {
            System.out.println(errorJson("Failed to read authentication status: " + messageOf(e)));
            return 1;
        }
    }

    /** CLI entry point for {@code kompile auth --web-action} (single JSON request on stdin). */
    static int runWebAction() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            JsonNode request = line == null || line.isBlank() ? MAPPER.createObjectNode() : MAPPER.readTree(line);
            ObjectNode response = handleAction(request, CredentialStore.create(), new OAuthProviderRegistry());
            System.out.println(MAPPER.writeValueAsString(response));
            return response.path("ok").asBoolean(false) ? 0 : 1;
        } catch (Exception e) {
            System.out.println(errorJson("Auth action failed: " + messageOf(e)));
            return 1;
        }
    }

    /** CLI entry point for {@code kompile auth --web-login} (interactive NDJSON over stdio). */
    static int runWebLogin() {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        PrintWriter writer = new PrintWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true);
        return runInteractiveLogin(reader, writer, CredentialStore.create(), new OAuthProviderRegistry(), NativeProbes.live());
    }

    static ObjectNode buildStatus(
            CredentialStore store,
            OAuthProviderRegistry registry,
            NativeProbes probes) throws IOException {
        CompletableFuture<NativeCliAuth.AgyAccountState> agyFuture = CompletableFuture.supplyAsync(probes::agyState);
        CompletableFuture<LiveModelDiscovery.ClaudeCodeLogin> claudeFuture = CompletableFuture.supplyAsync(probes::claudeLogin);

        NativeCliAuth.AgyAccountState agyState = awaitOrDefault(agyFuture, new NativeCliAuth.AgyAccountState(false, null), 20);
        LiveModelDiscovery.ClaudeCodeLogin claudeLogin = awaitOrDefault(claudeFuture,
                new LiveModelDiscovery.ClaudeCodeLogin(false, null, null, false), 15);
        AgyNativeLogin.Accounts agyAccounts = probes.agyAccounts();

        List<CredentialStore.CredentialInfo> allStored = store.list();
        Map<String, List<CredentialStore.CredentialInfo>> byProvider = new LinkedHashMap<>();
        for (CredentialStore.CredentialInfo info : allStored) {
            byProvider.computeIfAbsent(normalize(info.providerId()), ignored -> new ArrayList<>()).add(info);
        }

        ObjectNode root = MAPPER.createObjectNode();
        root.put("ok", true);
        ArrayNode providers = root.putArray("providers");
        Set<String> emitted = new LinkedHashSet<>();

        // 1. Antigravity (Google Gemini native CLI login)
        {
            ObjectNode agy = providers.addObject();
            agy.put("id", "agy");
            agy.put("label", "Antigravity (Google Gemini)");
            agy.put("vendor", "gemini");
            agy.put("kind", "native");
            agy.put("connected", agyState.signedIn());
            if (agyState.account() != null && !agyState.account().isBlank()) {
                agy.put("activeAccount", agyState.account());
            }
            ArrayNode known = agy.putArray("knownAccounts");
            if (agyAccounts != null) {
                agyAccounts.all().forEach(known::add);
            }
            agy.put("statusText", agyState.signedIn()
                    ? "Signed in as " + agyState.summary()
                    : "Not signed in to Antigravity CLI (agy)");
            agy.putArray("loginMethods").add("native");
            agy.put("supportsApiKey", false);
            agy.put("interactiveLogin", true);
            agy.putArray("credentials");
            emitted.add("agy");
        }

        // 2. Claude Code (Anthropic native CLI + setup tokens)
        {
            List<CredentialStore.CredentialInfo> claudeCreds = byProvider.getOrDefault("claude-code", List.of());
            String activeName = store.activeCredentialName("claude-code");
            boolean connected = claudeLogin.loggedIn() || !claudeCreds.isEmpty();
            ObjectNode claude = providers.addObject();
            claude.put("id", "claude-code");
            claude.put("label", "Claude Code (Anthropic Subscription)");
            claude.put("vendor", "anthropic");
            claude.put("kind", "oauth");
            claude.put("connected", connected);
            if (activeName != null && !activeName.isBlank()) {
                claude.put("activeAccount", activeName);
            } else if (claudeLogin.loggedIn()) {
                String label = claudeLogin.subscriptionType() != null && !claudeLogin.subscriptionType().isBlank()
                        ? "Claude Code (" + claudeLogin.subscriptionType() + ")" : "Claude Code native login";
                claude.put("activeAccount", label);
            }
            claude.put("statusText", claudeLogin.describe());
            ArrayNode methods = claude.putArray("loginMethods");
            registry.find("claude-code").ifPresent(flow ->
                    flow.loginMethods().forEach(m -> methods.add(m.id())));
            claude.put("supportsApiKey", false);
            claude.put("interactiveLogin", methods.size() > 0);
            appendCredentials(claude.putArray("credentials"), claudeCreds, activeName);
            emitted.add("claude-code");
        }

        // 3. Direct chat providers + their linked OAuth flows (OpenAI / Codex, Anthropic, Gemini, Copilot, etc.)
        for (ChatProvider descriptor : ChatProviderRegistry.directProviders()) {
            String id = normalize(descriptor.id());
            if (id.isEmpty() || "kompile".equals(id) || "kompile-local".equals(id) || "custom".equals(id)) {
                continue;
            }
            if (!emitted.add(id)) {
                continue;
            }
            Optional<String> oauthIdOpt = registry.oauthProviderForVendor(id);
            String oauthId = oauthIdOpt.map(WebAuthBridge::normalize).orElse(null);
            // Anthropic OAuth is already surfaced under claude-code above.
            if ("claude-code".equals(oauthId)) {
                oauthId = null;
            }
            OAuthProviderFlow oauthFlow = oauthId != null ? registry.find(oauthId).orElse(null) : null;

            List<CredentialStore.CredentialInfo> combinedCreds = new ArrayList<>();
            String activeDirect = store.activeCredentialName(id);
            combinedCreds.addAll(byProvider.getOrDefault(id, List.of()));
            String activeOAuth = null;
            if (oauthId != null && !oauthId.equals(id)) {
                activeOAuth = store.activeCredentialName(oauthId);
                combinedCreds.addAll(byProvider.getOrDefault(oauthId, List.of()));
                emitted.add(oauthId);
            }

            boolean supportsApiKey = descriptor.supportsApiKey();
            boolean hasOAuth = oauthFlow != null;
            String kind = hasOAuth && supportsApiKey ? "oauth+api-key"
                    : hasOAuth ? "oauth" : "api-key";
            boolean connected = !combinedCreds.isEmpty();
            String activeAccount = activeOAuth != null ? activeOAuth
                    : activeDirect != null ? activeDirect
                    : combinedCreds.isEmpty() ? null : combinedCreds.get(0).credentialName();

            ObjectNode node = providers.addObject();
            node.put("id", id);
            node.put("label", descriptor.displayName());
            node.put("vendor", normalize(descriptor.vendorId()));
            node.put("kind", kind);
            if (oauthId != null) {
                node.put("oauthProvider", oauthId);
            }
            node.put("connected", connected);
            if (activeAccount != null && !activeAccount.isBlank()) {
                node.put("activeAccount", activeAccount);
            }
            node.put("statusText", connected
                    ? combinedCreds.size() + " stored credential" + (combinedCreds.size() == 1 ? "" : "s")
                    + (activeAccount != null ? " (active: " + activeAccount + ")" : "")
                    : "No stored credentials");
            ArrayNode methods = node.putArray("loginMethods");
            if (oauthFlow != null) {
                oauthFlow.loginMethods().forEach(m -> methods.add(m.id()));
            }
            node.put("supportsApiKey", supportsApiKey);
            node.put("interactiveLogin", hasOAuth);
            ArrayNode credsArray = node.putArray("credentials");
            appendCredentials(credsArray, byProvider.getOrDefault(id, List.of()), activeDirect);
            if (oauthId != null && !oauthId.equals(id)) {
                appendCredentials(credsArray, byProvider.getOrDefault(oauthId, List.of()), activeOAuth);
            }
        }

        // 4. Remaining built-in OAuth flows not tied to a direct chat provider above (e.g. github-copilot)
        List<OAuthProviderFlow> remainingFlows = registry.flows().stream()
                .sorted(Comparator.comparing(OAuthProviderFlow::providerId))
                .toList();
        for (OAuthProviderFlow flow : remainingFlows) {
            String id = normalize(flow.providerId());
            if (!emitted.add(id)) {
                continue;
            }
            List<CredentialStore.CredentialInfo> creds = byProvider.getOrDefault(id, List.of());
            String active = store.activeCredentialName(id);
            ObjectNode node = providers.addObject();
            node.put("id", id);
            node.put("label", ChatProviderRegistry.label(id));
            node.put("vendor", normalize(flow.userFacingProviderId()));
            node.put("kind", flow.supportsApiKey() ? "oauth+api-key" : "oauth");
            node.put("oauthProvider", id);
            node.put("connected", !creds.isEmpty());
            if (active != null && !active.isBlank()) {
                node.put("activeAccount", active);
            }
            node.put("statusText", creds.isEmpty()
                    ? "Not signed in"
                    : creds.size() + " stored credential" + (creds.size() == 1 ? "" : "s")
                    + (active != null ? " (active: " + active + ")" : ""));
            ArrayNode methods = node.putArray("loginMethods");
            flow.loginMethods().forEach(m -> methods.add(m.id()));
            node.put("supportsApiKey", flow.supportsApiKey());
            node.put("interactiveLogin", true);
            appendCredentials(node.putArray("credentials"), creds, active);
        }

        return root;
    }

    static ObjectNode handleAction(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry) throws IOException {
        if (request == null || !request.isObject()) {
            return errorNode("Expected JSON object request.");
        }
        String action = text(request, "action");
        if (action == null) {
            return errorNode("Missing required field: action.");
        }
        return switch (action.toLowerCase(Locale.ROOT)) {
            case "api-key" -> saveApiKey(request, store);
            case "switch" -> switchCredential(request, store);
            case "logout" -> logoutCredential(request, store, registry);
            default -> errorNode("Unsupported auth action: " + action);
        };
    }

    private static ObjectNode saveApiKey(JsonNode request, CredentialStore store) throws IOException {
        String provider = normalize(text(request, "provider"));
        String apiKey = text(request, "apiKey");
        String credentialName = text(request, "credentialName");
        boolean activate = request.path("activate").asBoolean(true);
        if (provider.isEmpty()) {
            return errorNode("Provider is required.");
        }
        if (apiKey == null || apiKey.isBlank()) {
            return errorNode("API key must not be blank.");
        }
        if (credentialName == null || credentialName.isBlank()) {
            store.putApiKey(provider, apiKey);
        } else {
            store.putApiKey(provider, credentialName, apiKey, activate);
        }
        String savedName = credentialName == null || credentialName.isBlank()
                ? store.activeCredentialName(provider)
                : credentialName.trim().toLowerCase(Locale.ROOT);
        if (activate && savedName != null) {
            store.switchCredential(provider, savedName, true);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        if (savedName != null) out.put("credentialName", savedName);
        out.put("message", "Saved API key for " + provider
                + (savedName != null ? " as '" + savedName + "'" : "") + ".");
        return out;
    }

    private static ObjectNode switchCredential(JsonNode request, CredentialStore store) throws IOException {
        String provider = normalize(text(request, "provider"));
        String credentialName = text(request, "credentialName");
        if (provider.isEmpty() || credentialName == null || credentialName.isBlank()) {
            return errorNode("Both provider and credentialName are required.");
        }
        String unusable = ChatConfig.unusableCredentialReason(provider, credentialName);
        if (unusable != null) {
            return errorNode(unusable);
        }
        if (!store.switchCredential(provider, credentialName, true)) {
            return errorNode("No credential named '" + credentialName + "' exists for " + provider + ".");
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        out.put("credentialName", credentialName);
        out.put("message", "Switched " + provider + " to '" + credentialName + "'.");
        return out;
    }

    private static ObjectNode logoutCredential(
            JsonNode request,
            CredentialStore store,
            OAuthProviderRegistry registry) throws IOException {
        String provider = normalize(text(request, "provider"));
        String credentialName = text(request, "credentialName");
        if (provider.isEmpty()) {
            return errorNode("Provider is required.");
        }
        if ("agy".equals(provider) || "antigravity".equals(provider)) {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("provider", "agy");
            out.put("message", "Antigravity signs out inside its CLI (`agy` -> /logout). "
                    + "To switch Google accounts, click Sign in instead.");
            return out;
        }
        OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
        boolean removed = credentialName != null && !credentialName.isBlank()
                ? manager.logout(provider, credentialName)
                : manager.logout(provider);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("provider", provider);
        out.put("removed", removed);
        out.put("message", removed
                ? "Removed " + (credentialName != null ? "'" + credentialName + "' for " : "credentials for ") + provider + "."
                : "No stored credentials matched for " + provider + ".");
        return out;
    }

    static int runInteractiveLogin(
            BufferedReader reader,
            PrintWriter writer,
            CredentialStore store,
            OAuthProviderRegistry registry,
            NativeProbes probes) {
        WebJsonInteraction interaction = new WebJsonInteraction(reader, writer);
        try {
            String startLine = reader.readLine();
            if (startLine == null || startLine.isBlank()) {
                interaction.done(false, 2, null, "Missing login start payload.");
                return 2;
            }
            JsonNode start = MAPPER.readTree(startLine);
            String requested = normalize(text(start, "provider"));
            String method = text(start, "method");
            String credentialName = text(start, "credentialName");
            boolean manual = start.path("manual").asBoolean(true);
            String enterpriseDomain = text(start, "enterpriseDomain");
            String gateway = text(start, "gateway");

            if (requested.isEmpty()) {
                interaction.done(false, 2, null, "Provider is required.");
                return 2;
            }

            if ("agy".equals(requested) || "antigravity".equals(requested)) {
                AgyNativeLogin.Accounts accounts = probes.agyAccounts();
                if (accounts != null && !accounts.isEmpty()) {
                    interaction.info("Known agy accounts: " + String.join(", ", accounts.all())
                            + " (completing this sign-in switches the active Google account).");
                }
                AgyNativeLogin.Result result = probes.loginAgy(interaction);
                interaction.done(result.succeeded(), result.exitCode(), result.account(), result.message());
                return result.exitCode();
            }

            String oauthProvider = AuthCommand.LoginCommand.oauthCredentialProviderId(registry, requested);
            Optional<OAuthProviderFlow> flow = registry.find(oauthProvider);
            if (flow.isEmpty()) {
                interaction.done(false, 2, null,
                        "Provider '" + requested + "' does not have an interactive web sign-in flow. "
                                + "Use API key authentication or run `kompile auth login " + requested + "` in a terminal.");
                return 2;
            }

            AuthCommand.LoginCommand.ensureClientRegistration(registry, oauthProvider);
            OAuthCredentialManager manager = new OAuthCredentialManager(store, registry);
            OAuthProviderFlow.LoginOptions options = new OAuthProviderFlow.LoginOptions(
                    method,
                    manual,
                    enterpriseDomain,
                    gateway);
            ManagedCredential credential = manager.login(
                    oauthProvider,
                    credentialName,
                    true,
                    options,
                    interaction);
            String savedName = store.credentialName(oauthProvider, credential);
            store.switchCredential(oauthProvider, savedName, true);
            Map<String, String> meta = credential.getMetadata();
            String identity = meta.get("email");
            if (identity == null || identity.isBlank()) identity = meta.get("accountId");
            if (identity == null || identity.isBlank()) identity = savedName;
            interaction.done(true, 0, identity,
                    "Signed in to " + oauthProvider + " as '" + savedName + "' (active).");
            return 0;
        } catch (CancelledException cancelled) {
            interaction.done(false, 130, null, "Sign-in cancelled.");
            return 130;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            interaction.done(false, 130, null, "Sign-in interrupted.");
            return 130;
        } catch (Exception e) {
            interaction.done(false, 1, null, "Sign-in failed: " + messageOf(e));
            return 1;
        }
    }

    private static final class CancelledException extends IOException {
        CancelledException() {
            super("Cancelled by user");
        }
    }

    /** NDJSON implementation of {@link OAuthProviderFlow.Interaction} for web clients. */
    static final class WebJsonInteraction implements OAuthProviderFlow.Interaction {
        private final BufferedReader reader;
        private final PrintWriter writer;
        private final AtomicInteger nextPromptId = new AtomicInteger(1);

        WebJsonInteraction(BufferedReader reader, PrintWriter writer) {
            this.reader = reader;
            this.writer = writer;
        }

        private synchronized void emit(ObjectNode event) {
            try {
                writer.println(MAPPER.writeValueAsString(event));
                writer.flush();
            } catch (Exception ignored) {
            }
        }

        @Override
        public void info(String message) {
            if (message == null || message.isBlank()) return;
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "info");
            event.put("message", message);
            emit(event);
        }

        @Override
        public void authorizationUrl(URI url, String instructions) {
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "url");
            if (url != null) event.put("url", url.toString());
            if (instructions != null && !instructions.isBlank()) event.put("instructions", instructions);
            emit(event);
        }

        @Override
        public void deviceCode(String userCode, URI verificationUri, Integer intervalSeconds, Integer expiresInSeconds) {
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "device_code");
            if (userCode != null) event.put("userCode", userCode);
            if (verificationUri != null) event.put("verificationUri", verificationUri.toString());
            if (intervalSeconds != null) event.put("intervalSeconds", intervalSeconds);
            if (expiresInSeconds != null) event.put("expiresInSeconds", expiresInSeconds);
            emit(event);
        }

        @Override
        public String prompt(String message) throws IOException {
            return readReply(message, false);
        }

        @Override
        public String secret(String message) throws IOException {
            return readReply(message, true);
        }

        private String readReply(String message, boolean secret) throws IOException {
            String promptId = Integer.toString(nextPromptId.getAndIncrement());
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "prompt");
            event.put("promptId", promptId);
            event.put("message", message == null ? "" : message);
            event.put("secret", secret);
            emit(event);

            while (true) {
                String line = reader.readLine();
                if (line == null) {
                    throw new CancelledException();
                }
                if (line.isBlank()) {
                    continue;
                }
                JsonNode frame = MAPPER.readTree(line);
                String type = frame.path("type").asText("");
                if ("cancel".equalsIgnoreCase(type)) {
                    throw new CancelledException();
                }
                if ("reply".equalsIgnoreCase(type)) {
                    String replyId = frame.path("promptId").asText("");
                    if (replyId.isEmpty() || promptId.equals(replyId)) {
                        return frame.path("value").asText("");
                    }
                }
            }
        }

        void done(boolean ok, int exitCode, String account, String message) {
            ObjectNode event = MAPPER.createObjectNode();
            event.put("type", "done");
            event.put("ok", ok);
            event.put("exitCode", exitCode);
            if (account != null && !account.isBlank()) event.put("account", account);
            if (message != null && !message.isBlank()) event.put("message", message);
            emit(event);
        }
    }

    private static void appendCredentials(
            ArrayNode target,
            List<CredentialStore.CredentialInfo> credentials,
            String activeName) {
        for (CredentialStore.CredentialInfo info : credentials) {
            ObjectNode item = target.addObject();
            item.put("providerId", info.providerId());
            item.put("name", info.credentialName());
            item.put("type", info.type());
            if (info.identity() != null && !info.identity().isBlank()) {
                item.put("identity", info.identity());
            }
            if (info.status() != null && !info.status().isBlank()) {
                item.put("status", info.status());
            }
            item.put("active", activeName != null && activeName.equalsIgnoreCase(info.credentialName()));
        }
    }

    private static <T> T awaitOrDefault(CompletableFuture<T> future, T fallback, long timeoutSeconds) {
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            future.cancel(true);
            return fallback;
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        String s = value.asText(null);
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static ObjectNode errorNode(String message) {
        return MAPPER.createObjectNode().put("ok", false).put("error", message);
    }

    private static String errorJson(String message) {
        try {
            return MAPPER.writeValueAsString(errorNode(message));
        } catch (Exception ignored) {
            return "{\"ok\":false,\"error\":\"Auth error\"}";
        }
    }

    private static String messageOf(Throwable t) {
        return t == null || t.getMessage() == null || t.getMessage().isBlank()
                ? (t == null ? "Unknown error" : t.getClass().getSimpleName())
                : t.getMessage();
    }
}
