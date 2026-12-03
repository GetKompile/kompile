/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.OAuthCredentialIdentity;
import ai.kompile.cli.main.auth.oauth.OAuthProviderFlow.RequestAuth;
import ai.kompile.cli.main.chat.config.VendorUsageService;
import com.fasterxml.jackson.databind.JsonNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Opaque keys naming the vendor account a credential belongs to, so a quota reading and the
 * requests it is compared with are matched by account rather than by token (tokens rotate on
 * refresh; the underlying ids do not). A key is {@code <vendor>:<16 hex>}, a keyed hash
 * (HMAC-SHA256 under a per-install secret) of the vendor's own ids:
 * <ul>
 *   <li>Claude: the organization uuid and account uuid ({@code /api/oauth/profile}, Claude Code's
 *       {@code session-owner} session line, or its telemetry's {@code organization.id} and
 *       {@code user.account_uuid});</li>
 *   <li>ChatGPT/Codex: the token's {@code chatgpt_account_id} (the workspace that holds the
 *       quota) and {@code chatgpt_user_id};</li>
 *   <li>another OAuth login (GitHub Copilot's user id, Google's account id, Radius's organization and
 *       principal): the identity stored with the credential at sign-in. Antigravity (agy) turns
 *       carry no Kompile credential; they are the Google login {@code kompile auth login agy}
 *       recorded, the same key as the Gemini OAuth route;</li>
 *   <li>an API key, for every vendor (Anthropic, OpenAI, Z.AI, OpenRouter, DeepSeek, OpenCode Go, …):
 *       the key itself, marked {@code <vendor>:key-<16 hex>}, since the key is what is billed.</li>
 * </ul>
 * Raw ids, emails and tokens are never stored; the keyed hash cannot be looked up elsewhere.
 */
public final class UsageAccounts {
    public static final String CLAUDE = "claude";
    public static final String OPENAI_CODEX = "openai-codex";
    /** Gemini's vendor tag; its OAuth login is also the agy route's account. */
    public static final String GEMINI = "gemini";
    /**
     * The vendors whose plans {@link VendorUsageService} reads quota windows for. A key on one of
     * them spends a plan's allowance (an OpenCode Go key, a Z.AI coding-plan key), so it is a plan
     * key, not a key charged per token, before any reading of it is taken.
     */
    public static final Set<String> QUOTA_WINDOW_VENDORS = Set.of(CLAUDE, OPENAI_CODEX, "zai", VendorUsageService.OPENCODE_GO);
    static final String SECRET_FILE = "account-key";
    private static final String OPENAI_AUTH = "https://api.openai.com/auth";
    private static final Map<Path, byte[]> SECRETS = new ConcurrentHashMap<>();

    private UsageAccounts() { }

    /** A Claude account; null unless both ids are present. */
    public static String claude(String organizationUuid, String accountUuid) {
        return blank(organizationUuid) || blank(accountUuid) ? null
                : key(CLAUDE, "", organizationUuid.strip().toLowerCase(Locale.ROOT),
                accountUuid.strip().toLowerCase(Locale.ROOT));
    }

    /** A ChatGPT/Codex account from its workspace id and (when known) the user id. */
    public static String codex(String chatgptAccountId, String chatgptUserId) {
        if (blank(chatgptAccountId)) return null;
        return key(OPENAI_CODEX, "", chatgptAccountId.strip(), blank(chatgptUserId) ? "" : chatgptUserId.strip());
    }

    /**
     * A ChatGPT/Codex account from a login access token's claims; {@code accountHeader} (the
     * {@code ChatGPT-Account-Id} the route sends) stands in when the token carries no workspace id.
     */
    public static String codexFromToken(String accessToken, String accountHeader) {
        JsonNode auth = claims(accessToken).path(OPENAI_AUTH);
        String account = auth.path("chatgpt_account_id").asText("");
        return codex(account.isBlank() ? accountHeader : account, auth.path("chatgpt_user_id").asText(""));
    }

    /** A vendor whose quota belongs to an API key, not to an account it exposes. */
    public static String apiKey(String vendor, String key) {
        return blank(vendor) || blank(key) ? null : key(vendor, "key-", key.strip());
    }

    /**
     * The account a request on {@code vendor}'s route is charged to, worked out from the
     * credential alone (no network). Null for a vendor whose account needs a lookup (Claude).
     */
    public static String offline(String vendor, RequestAuth auth) {
        if (auth == null || blank(auth.token()) || blank(vendor)) return null;
        String v = vendor.toLowerCase(Locale.ROOT);
        if (v.equals(OPENAI_CODEX) || v.equals("openai") && auth.oauth()) {
            String header = auth.headers().entrySet().stream()
                    .filter(e -> "chatgpt-account-id".equalsIgnoreCase(e.getKey()))
                    .map(Map.Entry::getValue).findFirst().orElse(null);
            return codexFromToken(auth.token(), header);
        }
        // Another OAuth login is its stored identity (OAuthCredentialIdentity.identityKey: the
        // vendor's account id / subject and tenant), which survives token rotation; null when the
        // login named none. Any other vendor's API key is the account its requests are charged to.
        if (auth.oauth()) {
            String identity = auth.credentialIdentity();
            return blank(identity) ? null : key(v, "", identity);
        }
        return apiKey(v, auth.token());
    }

    /**
     * The account an agy turn is charged to: the Google login {@code kompile auth login agy}
     * recorded ({@code recorded}, stored for the Gemini vendor). agy itself runs on its own cached
     * login, so when its active Google account ({@code agyActiveAccount}, an email) is known and is
     * not the recorded login's email, the turn is left unattributed rather than charged to the
     * wrong account. Null when the login recorded no account id.
     */
    public static String agyLogin(ManagedCredential recorded, String agyActiveAccount) {
        String identity = OAuthCredentialIdentity.identityKey(GEMINI, recorded);
        if (blank(identity)) return null;
        String email = recorded.getMetadata("email");
        if (!blank(agyActiveAccount) && !blank(email)
                && !email.strip().equalsIgnoreCase(agyActiveAccount.strip())) return null;
        return key(GEMINI, "", identity);
    }

    /** The vendor part of an account key, or null. */
    public static String vendor(String account) {
        int colon = account == null ? -1 : account.indexOf(':');
        return colon <= 0 ? null : account.substring(0, colon);
    }

    /** True when the account is a key fingerprint rather than a vendor account. */
    public static boolean isKey(String account) {
        return account != null && account.contains(":key-");
    }

    /** A key on a vendor whose plans have quota windows ({@link #QUOTA_WINDOW_VENDORS}): its use is a share of an allowance. */
    public static boolean isPlanKey(String account) {
        return isKey(account) && QUOTA_WINDOW_VENDORS.contains(vendor(account));
    }

    /** A short label for display: {@code claude 3f2a91c0}. */
    public static String label(String account) {
        if (account == null) return "unknown account";
        int colon = account.indexOf(':');
        if (colon <= 0) return account;
        String id = account.substring(colon + 1);
        boolean key = id.startsWith("key-");
        if (key) id = id.substring(4);
        return account.substring(0, colon) + (key ? " key " : " ") + id.substring(0, Math.min(8, id.length()));
    }

    /** A keyed hash of {@code parts}; also used for non-secret route names that must not be stored raw. */
    static String key(String vendor, String marker, String... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret(), "HmacSHA256"));
            mac.update(vendor.getBytes(StandardCharsets.UTF_8));
            for (String part : parts) {
                mac.update((byte) 0);
                mac.update(part.getBytes(StandardCharsets.UTF_8));
            }
            byte[] digest = mac.doFinal();
            return vendor + ":" + marker + HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException | IOException unavailable) {
            // Without the secret no key is safe to store: the account stays unknown.
            return null;
        }
    }

    /** The per-install secret under {@code ~/.kompile/usage}, created once (owner-only). */
    private static byte[] secret() throws IOException {
        Path file = KompileHome.homeDirectory().toPath().resolve("usage").resolve(SECRET_FILE);
        byte[] cached = SECRETS.get(file);
        if (cached != null) return cached;
        synchronized (SECRETS) {
            cached = SECRETS.get(file);
            if (cached != null) return cached;
            byte[] value = readOrCreate(file);
            SECRETS.put(file, value);
            return value;
        }
    }

    private static byte[] readOrCreate(Path file) throws IOException {
        if (Files.isRegularFile(file)) return decode(Files.readString(file));
        Files.createDirectories(file.getParent());
        byte[] fresh = new byte[32];
        new SecureRandom().nextBytes(fresh);
        try {
            Files.writeString(file, Base64.getEncoder().encodeToString(fresh), StandardCharsets.US_ASCII,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException notPosix) {
                // The home directory's own permissions protect it there.
            }
            return fresh;
        } catch (FileAlreadyExistsException raced) {
            // Another process created it first: every process must use the same secret.
            return decode(Files.readString(file));
        }
    }

    private static byte[] decode(String text) throws IOException {
        try {
            byte[] value = Base64.getDecoder().decode(text.strip());
            if (value.length < 16) throw new IOException("usage account secret is too short");
            return value;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("usage account secret is unreadable", invalid);
        }
    }

    private static JsonNode claims(String token) {
        if (token != null && token.length() <= 65536) {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                try {
                    JsonNode payload = JsonUtils.standardMapper().readTree(Base64.getUrlDecoder().decode(parts[1]));
                    if (payload != null && payload.isObject()) return payload;
                } catch (Exception opaque) {
                    // An opaque token carries no claims.
                }
            }
        }
        return JsonUtils.standardMapper().createObjectNode();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
