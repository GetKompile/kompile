/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.OAuthCredentialIdentity;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import ai.kompile.cli.main.usage.ClaudeAccountBackfill.Miss;
import ai.kompile.cli.main.usage.ClaudeAccountBackfill.Resolution;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The account a request on Kompile's own client was charged to, read from what its chat saved
 * ({@code <session>.chat-config.json}) when its journal line predates per-request accounts:
 * <ul>
 *   <li>the credential the chat pins for the request's provider ({@code credentialNames}), keyed
 *       exactly as live attribution keys it ({@link UsageAccounts#offline}: an API key is its own
 *       account, an OAuth login its stored identity);</li>
 *   <li>for OpenCode with no pin, OpenCode's own login: the key {@code opencode auth login} stored for
 *       the model's provider ({@link QuotaSampler#openCodeOwnKey}), as live attribution reads it.</li>
 * </ul>
 * A chat keeps one pin per credential store and changes it only while on that store's route, so the
 * pin it saved is the one its last request there ran on. A chat on the global scope pins nothing (it
 * ran on whichever login was active then), so its requests stay unattributed. Secrets are only hashed
 * through {@link UsageAccounts}, never kept or shown.
 */
final class ChatPinnedAccounts {
    private final Path conversations;
    private final Supplier<CredentialStore> credentials;
    private final Supplier<Path> openCodeAuth;
    /** Per session: the saved pins, or empty when the chat saved no settings. */
    private final Map<String, Optional<Pins>> chats = new HashMap<>();
    /** Per credential store + name: the resolution, so the store is read once per credential. */
    private final Map<String, Resolution> resolved = new HashMap<>();
    /** Credential store + name of the pinned credentials that are OAuth logins. */
    private final Set<String> oauth = new HashSet<>();
    private CredentialStore store;

    /** Per account: the pinned credential that names it, so a report can read that key's quota. */
    private final Map<String, Pinned> byAccount = new HashMap<>();

    /** What a chat saved about its logins: its scope and the credential it pins per store. */
    record Pins(boolean global, Map<String, String> names) { }

    /** A credential a chat pins (a name in the credential store, never its secret), with a model its requests ran. */
    record Pinned(String provider, String name, boolean oauth, String model) {
        /** A route on exactly this credential, as the chat ran it: for a quota reading of it. */
        ChatConfig config() {
            ChatConfig config = new ChatConfig();
            config.setProvider(provider);
            config.setModel(model);
            config.setAuthenticationMethod(oauth ? "oauth" : "api-key");
            config.setAuthenticationScope("session");
            config.setCredentialName(name);
            return config;
        }
    }

    ChatPinnedAccounts(Path conversations, Supplier<CredentialStore> credentials, Supplier<Path> openCodeAuth) {
        this.conversations = conversations;
        this.credentials = credentials;
        this.openCodeAuth = openCodeAuth;
    }

    static ChatPinnedAccounts defaults(Path conversations) {
        return new ChatPinnedAccounts(conversations, CredentialStore::create, QuotaSampler::openCodeAuthFile);
    }

    /** The account {@code entry} ran on by its chat's saved pin, or why there is none. */
    Resolution resolve(Entry entry) {
        if (entry.provider() == null) return new Resolution(null, Miss.NO_SAVED_ROUTE);
        Optional<Pins> saved = savedPins(entry.sessionId());
        if (saved.isEmpty() && entry.parentSessionId() != null) {
            saved = savedPins(entry.parentSessionId());
        }
        if (saved.isEmpty()) return new Resolution(null, Miss.NO_SAVED_ROUTE);
        Pins pins = saved.get();
        String provider = entry.provider().toLowerCase(Locale.ROOT);
        String storeId = ChatConfig.credentialStoreFor(provider);
        String name = pins.global() ? null : pins.names().get(storeId);
        if (name == null) {
            // OpenCode on its own login: no Kompile credential is pinned, opencode serve holds the key.
            if (!pins.global() && "opencode".equals(provider)) {
                String own = QuotaSampler.openCodeOwnKey(entry.model(), openCodeAuth.get());
                if (own != null) return new Resolution(own, null);
            }
            return new Resolution(null, Miss.NO_PIN);
        }
        String vendor = vendor(provider, entry.model());
        Resolution resolution = resolved.computeIfAbsent(storeId + '\u0000' + name + '\u0000' + vendor,
                k -> account(storeId, name, vendor));
        if (resolution.account() != null) {
            byAccount.putIfAbsent(resolution.account(), new Pinned(provider, name, oauth.contains(storeId + '\u0000' + name), entry.model()));
        }
        return resolution;
    }

    private Optional<Pins> savedPins(String session) {
        if (session == null || !session.matches("[A-Za-z0-9_-]{1,128}")) return Optional.empty();
        return chats.computeIfAbsent(session,
                s -> Optional.ofNullable(pins(conversations.resolve(s + ".chat-config.json"))));
    }

    /** The pinned credential a {@link #resolve} call found {@code account} on; null for any other (an agent's own login). */
    Pinned credentialOf(String account) {
        return account == null ? null : byAccount.get(account);
    }

    /** The vendor tag live attribution keys a route's account under ({@link QuotaSampler#vendor}, else the provider). */
    private static String vendor(String provider, String model) {
        if ("opencode".equals(provider) && model != null
                && model.toLowerCase(Locale.ROOT).startsWith(VendorUsageService.OPENCODE_GO + "/")) {
            return VendorUsageService.OPENCODE_GO;
        }
        return provider;
    }

    private Resolution account(String storeId, String name, String vendor) {
        ManagedCredential credential;
        try {
            if (store == null) store = credentials.get();
            credential = store.read(storeId, name);
        } catch (IOException | RuntimeException unreadable) {
            return new Resolution(null, Miss.PIN_UNREADABLE);
        }
        if (credential == null) return new Resolution(null, Miss.PIN_GONE);
        RequestAuth auth;
        if (credential.isApiKey() && credential.getKey() != null && !credential.getKey().isBlank()) {
            auth = RequestAuth.apiKey(credential.getKey());
        } else if (credential.isOAuth()) {
            oauth.add(storeId + '\u0000' + name);
            auth = RequestAuth.oauth(credential.getAccess(), null, Map.of())
                    .withCredential(name, OAuthCredentialIdentity.identityKey(storeId, credential));
        } else {
            return new Resolution(null, Miss.PIN_GONE);
        }
        String account = UsageAccounts.offline(vendor, auth);
        return new Resolution(account, account == null ? Miss.PIN_NAMES_NO_ACCOUNT : null);
    }

    /** The chat's saved scope and pins; null when it saved no settings or they cannot be read. */
    static Pins pins(Path config) {
        if (!Files.isRegularFile(config)) return null;
        try {
            JsonNode root = JsonUtils.standardMapper().readTree(config.toFile());
            boolean global = "global".equals(root.path("authenticationScope").asText("session"));
            Map<String, String> names = new HashMap<>();
            JsonNode pinned = root.path("credentialNames");
            for (Iterator<Map.Entry<String, JsonNode>> it = pinned.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> pin = it.next();
                if (pin.getValue().isTextual() && !pin.getValue().asText().isBlank()) {
                    names.put(pin.getKey().toLowerCase(Locale.ROOT), pin.getValue().asText().strip());
                }
            }
            return new Pins(global, Map.copyOf(names));
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }
}
