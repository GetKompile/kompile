/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.oauth.ClaudeCodeOAuthFlow;
import ai.kompile.utils.HashUtils;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Claude account a stored setup token belongs to, kept in the credential's own metadata
 * ({@value #METADATA}, an opaque {@link UsageAccounts} key — never an id or a token). A setup token
 * belongs to one account for its whole life, so once known it attributes every request run on it,
 * including requests whose session log has not named an organization yet. It is recorded at first
 * use: from the profile the first quota reading looks up with the token ({@link QuotaSampler}), or
 * from the first turn a claude process running on the token reports ({@link ClaudeSessionOwner}).
 * Never throws.
 */
public final class ClaudeTokenAccounts {
    public static final String METADATA = "claudeAccount";
    /** By token hash: the recorded account, "" when none is. Only this process's view; the store is the record. */
    private static final Map<String, String> KNOWN = new ConcurrentHashMap<>();

    private ClaudeTokenAccounts() { }

    /** The account recorded for the stored credential holding {@code token}; null when none is. */
    public static String of(String token) {
        if (token == null || token.isBlank()) return null;
        String recorded = KNOWN.computeIfAbsent(HashUtils.sha256Hex(token), hash -> {
            Stored stored = find(token);
            String account = stored == null ? null : stored.credential().getMetadata(METADATA);
            return account == null ? "" : account;
        });
        return recorded.isEmpty() ? null : recorded;
    }

    /** Record {@code account} on the stored credential holding {@code token}, when it differs. */
    public static void learn(String token, String account) {
        if (token == null || token.isBlank() || account == null || account.isBlank()) return;
        String hash = HashUtils.sha256Hex(token);
        if (account.equals(KNOWN.get(hash))) return;
        try {
            Stored stored = find(token);
            if (stored == null) return;
            if (!account.equals(stored.credential().getMetadata(METADATA))) {
                CredentialStore.create().modifyNamed(ClaudeCodeOAuthFlow.PROVIDER_ID, stored.name(),
                        current -> current == null || !token.equals(current.getAccess()) ? null : with(current, account));
            }
            KNOWN.put(hash, account);
        } catch (IOException | RuntimeException unwritable) {
            // Attribution falls back to the session log; the next request tries again.
        }
    }

    /** {@code credential} with its account recorded. */
    static ManagedCredential with(ManagedCredential credential, String account) {
        Map<String, String> metadata = new HashMap<>(credential.getMetadata());
        metadata.put(METADATA, account);
        return ManagedCredential.oauth(credential.getAccess(), credential.getRefresh(), credential.getExpires(), metadata);
    }

    /** Forget this process's view (tests that rewrite the store). */
    static void clear() {
        KNOWN.clear();
    }

    private record Stored(String name, ManagedCredential credential) { }

    private static Stored find(String token) {
        try {
            CredentialStore store = CredentialStore.create();
            for (CredentialStore.CredentialInfo info : store.list(ClaudeCodeOAuthFlow.PROVIDER_ID)) {
                ManagedCredential credential = store.read(ClaudeCodeOAuthFlow.PROVIDER_ID, info.credentialName());
                if (credential != null && token.equals(credential.getAccess())) return new Stored(info.credentialName(), credential);
            }
        } catch (IOException | RuntimeException unreadable) {
            // No store, or not readable: nothing recorded.
        }
        return null;
    }
}
