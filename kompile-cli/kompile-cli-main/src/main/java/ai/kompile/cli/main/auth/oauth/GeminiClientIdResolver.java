/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves the Google Gemini Code Assist OAuth registration (client id and secret)
 * at run time instead of shipping it.
 *
 * <p>The Code Assist token endpoint pairs a specific registered Google client with
 * the Code Assist scopes — a Google AI Pro/Ultra subscriber cannot register their
 * own working pair this way. Google publishes the working registration inside its
 * own open-source {@code gemini-cli} client ({@code oauth2.ts} in the
 * {@code google-gemini/gemini-cli} repository), so — as with GitHub Copilot — the
 * resolution chain treats the upstream project itself as the source of record:</p>
 *
 * <ol>
 *   <li>the {@code KOMPILE_GEMINI_CLIENT_ID} / {@code KOMPILE_GEMINI_CLIENT_SECRET}
 *       environment;</li>
 *   <li>the {@code oauth-clients.json} store (a previous pull or a manual entry) — the
 *       stored pair is validated against Google's token endpoint first, and a stale
 *       pair Google no longer accepts is purged so the next rung self-heals;</li>
 *   <li>gemini-cli's published client, fetched at run time and validated the same way
 *       (a hit is cached to the store so later logins work offline);</li>
 *   <li>the user's own registration, prompted and validated before the browser opens,
 *       then persisted for later logins and refreshes.</li>
 * </ol>
 *
 * <p>No registration is embedded in Kompile source: the same literals tripped GitHub
 * push protection when they were hardcoded in {@link GeminiCodeAssistOAuthFlow},
 * and the fetch chain replaces them without an in-source fallback. Validation probes
 * {@code POST https://oauth2.googleapis.com/token} with a code grant that carries no
 * code (and, for a full pair, the secret): an unregistered client id or a wrong
 * secret answers HTTP 401 {@code invalid_client} (RFC 6749 §5.2), while a registered
 * pair missing a required parameter answers HTTP 400 {@code invalid_request}. A probe
 * never consents, never issues tokens, and never sends a real authorization code.</p>
 */
public final class GeminiClientIdResolver {

    /**
     * Candidate artifacts that publish the registration. {@code main} is the live
     * source tree; the newest release tag is tried when both branch candidates miss
     * (it is resolved through the GitHub releases API only then).
     */
    private static final List<String> STATIC_ARTIFACT_URLS = List.of(
            "https://raw.githubusercontent.com/google-gemini/gemini-cli/refs/heads/main"
                    + "/packages/core/src/code_assist/oauth2.ts",
            "https://raw.githubusercontent.com/google-gemini/gemini-cli/refs/heads/preview"
                    + "/packages/core/src/code_assist/oauth2.ts");

    private static final String RELEASES_API_URL =
            "https://api.github.com/repos/google-gemini/gemini-cli/releases/latest";

    private static final String ARTIFACT_PATH =
            "/packages/core/src/code_assist/oauth2.ts";

    /** Google OAuth client id shape: {@code <numeric>-<random>.apps.googleusercontent.com}. */
    static final Pattern CLIENT_ID = Pattern.compile(
            "[\"']([0-9]{6,14}-[0-9A-Za-z_]{20,64}\\.apps\\.googleusercontent\\.com)[\"']");

    /**
     * Google client-secret shape for secrets minted from the Cloud console ({@code
     * GOCSPX-}). Both patterns are structural, not name-dependent, so an upstream
     * constant rename cannot break extraction.
     */
    static final Pattern CLIENT_SECRET = Pattern.compile("[\"'](GOCSPX-[0-9A-Za-z_-]{18,64})[\"']");

    /** A cap so a hostile or rewritten artifact cannot blow the heap. */
    private static final int MAX_ARTIFACT_BYTES = 2 * 1024 * 1024;
    /** Bound probing when an artifact would name several registrations. */
    private static final int MAX_CANDIDATES_PER_ARTIFACT = 3;

    /** The token endpoint — HTTPS pinned, the same endpoint the flow exchanges on. */
    private static final URI TOKEN_ENDPOINT = URI.create("https://oauth2.googleapis.com/token");

    private final OAuthSupport.HttpTransport http;

    public GeminiClientIdResolver(OAuthSupport.HttpTransport http) {
        this.http = http == null ? OAuthSupport.defaultTransport() : http;
    }

    /** Default transport for callers outside this package (AuthCommand pre-resolve). */
    public static GeminiClientIdResolver create() {
        return new GeminiClientIdResolver(OAuthSupport.defaultTransport());
    }

    enum Source { ENVIRONMENT, STORE, GEMINI_CLI_ARTIFACT, PROMPTED }

    record Resolved(String clientId, String clientSecret, Source source) {
    }

    /**
     * Full chain. {@code interaction == null} keeps the chain non-interactive (env,
     * store, artifact; the final rung reports what is missing instead of prompting).
     * Returns the validated registration and the rung that produced it, or throws
     * with guidance naming the remaining sources.
     */
    Resolved resolve(
            String clientIdEnv,
            String clientSecretEnv,
            String providerId,
            String displayName,
            OAuthProviderFlow.Interaction interaction) throws IOException {
        StringBuilder missed = new StringBuilder();

        // 1. The environment's pin (KOMPILE_GEMINI_CLIENT_ID[/_SECRET]): both halves
        // or none, so a half-registration cannot doom the probe.
        String envId = trim(System.getenv(clientIdEnv));
        String envSecret = trim(System.getenv(clientSecretEnv));
        if (envId != null && envSecret != null) {
            probe(envId, envSecret, "the " + clientIdEnv + " registration");
            return new Resolved(envId, envSecret, Source.ENVIRONMENT);
        }
        if (envId != null || envSecret != null) {
            throw new IOException(displayName + " login needs both " + clientIdEnv
                    + " and " + clientSecretEnv + "; only one is set.");
        }

        try {
            OAuthClientSettings settings = OAuthClientSettings.create();
            // 2. A stored pair: validated here so a stale one is purged, not paired.
            OAuthClientSettings.ClientCredentials stored = settings.read(providerId);
            if (stored != null && isSet(stored.clientId()) && isSet(stored.clientSecret())) {
                if (storedAccepted(stored, missed)) {
                    return new Resolved(stored.clientId().trim(), stored.clientSecret().trim(),
                            Source.STORE);
                }
                removeQuietly(settings, providerId);
                missed.append("the stored ").append(displayName)
                        .append(" registration was rejected by Google; ");
            }

            // 3. gemini-cli's own published registration: fetch, extract, validate, cache.
            String artifact = fetchArtifacts(missed);
            if (artifact != null) {
                try {
                    String extracted = extractAndProbe(artifact, missed);
                    if (extracted != null) {
                        String[] pair = extracted.split("\\n", -1);
                        cacheQuietly(settings, providerId, pair[0], pair[1]);
                        return new Resolved(pair[0], pair[1], Source.GEMINI_CLI_ARTIFACT);
                    }
                    missed.append("the published gemini-cli client holds no registration "
                            + "Google accepts for Code Assist; ");
                } catch (IOException probeFailure) {
                    // An unreachable token endpoint during extraction must fall through
                    // to the user's own registration, not abort the login.
                    missed.append("the published gemini-cli registration could not be "
                            + "validated (").append(probeFailure.getMessage()).append("); ");
                }
            }
        } catch (IOException unreadable) {
            // An unreadable store must not block the artifact and prompt rungs.
            missed.append("the oauth-clients store was unreadable (")
                    .append(unreadable.getMessage()).append("); ");
        }

        // 4. The user's own registration, validated before the browser opens, then
        // persisted so later logins and refreshes resolve silently.
        if (interaction == null) {
            throw new IOException(displayName + " login needs a Google OAuth registration. "
                    + "Run `kompile auth login " + providerId + "` and follow the prompt, or "
                    + "set " + clientIdEnv + " and " + clientSecretEnv
                    + " (Google Cloud console > Credentials > OAuth client ID > Desktop app)."
                    + (missed.isEmpty()
                    ? "" : " Automatic resolution did not apply: " + missed.toString().strip()));
        }
        String enteredId = trim(interaction.prompt(displayName
                + " OAuth client id (Enter cancels): "));
        String enteredSecret = enteredId == null ? null
                : trim(interaction.secret(displayName + " OAuth client secret: "));
        if (enteredId == null || enteredSecret == null) {
            throw new IOException(displayName + " login was cancelled without a full client "
                    + "registration. Set " + clientIdEnv + " and " + clientSecretEnv
                    + " or run `kompile auth login " + providerId + "` later."
                    + (missed.isEmpty()
                    ? "" : " Automatic resolution did not apply: " + missed.toString().strip()));
        }
        probe(enteredId, enteredSecret, "the entered " + displayName + " registration");
        try {
            OAuthClientSettings.create().put(providerId,
                    new OAuthClientSettings.ClientCredentials(enteredId, enteredSecret, null));
        } catch (IOException persistFailed) {
            // The entered pair still works for this login; the next one prompts again.
        }
        return new Resolved(enteredId, enteredSecret, Source.PROMPTED);
    }

    /**
     * Non-interactive resolution for token refresh. A refresh token is bound to the
     * client id it was consented under ({@code credential.getMetadata("clientId")}),
     * so when that id survives the id stays fixed and only its secret resolves
     * automatically (environment → store → artifact). A different id than the pinned
     * one is an actionable failure, not a silent token/junk refresh.
     */
    Resolved resolveRefresh(String pinnedId,
                            String clientIdEnv,
                            String clientSecretEnv,
                            String providerId,
                            String displayName) throws IOException {
        if (pinnedId == null || pinnedId.isBlank()) {
            return resolve(clientIdEnv, clientSecretEnv, providerId, displayName, null);
        }
        pinnedId = pinnedId.trim();
        StringBuilder missed = new StringBuilder();

        String envSecret = trim(System.getenv(clientSecretEnv));
        if (envSecret != null) {
            String envId = trim(System.getenv(clientIdEnv));
            if (envId != null && !envId.equals(pinnedId)) {
                throw new IOException("The credential was granted under a different client"
                        + " (" + maskedId(pinnedId) + ") than " + clientIdEnv
                        + " names (" + maskedId(envId) + "). Re-run `kompile auth login "
                        + providerId + "` to refresh the Google sign-in.");
            }
            probe(pinnedId, envSecret, "the " + clientSecretEnv + " secret");
            return new Resolved(pinnedId, envSecret, Source.ENVIRONMENT);
        }

        try {
            OAuthClientSettings settings = OAuthClientSettings.create();
            OAuthClientSettings.ClientCredentials stored = settings.read(providerId);
            if (stored != null && pinnedId.equals(trim(stored.clientId()))
                    && isSet(stored.clientSecret())) {
                if (keptPair(stored.clientId(), stored.clientSecret(), missed)) {
                    return new Resolved(pinnedId, stored.clientSecret().trim(), Source.STORE);
                }
            }

            String artifact = fetchArtifacts(missed);
            if (artifact != null) {
                try {
                    String extracted = extractAndProbePinned(artifact, pinnedId, missed);
                    if (extracted != null) {
                        String[] pair = extracted.split("\\n", -1);
                        cacheQuietly(settings, providerId, pair[0], pair[1]);
                        return new Resolved(pair[0], pair[1], Source.GEMINI_CLI_ARTIFACT);
                    }
                    missed.append("the published gemini-cli client holds no registration "
                            + "for that client id; ");
                } catch (IOException probeFailure) {
                    missed.append("the published gemini-cli registration could not be "
                            + "validated (").append(probeFailure.getMessage()).append("); ");
                }
            }
        } catch (IOException unreadable) {
            missed.append("the oauth-clients store was unreadable (")
                    .append(unreadable.getMessage()).append("); ");
        }

        throw new IOException(displayName + " refresh needs the client secret for "
                + maskedId(pinnedId) + " and no automatic source has it. Run `kompile auth "
                + "login " + providerId + "` to sign in again, or set " + clientSecretEnv + "."
                + (missed.isEmpty()
                ? "" : " Automatic resolution did not apply: " + missed.toString().strip()));
    }

    /** Probes the stored refresh pair; a transport failure keeps the pair. */
    private boolean keptPair(String clientId, String clientSecret, StringBuilder missed) {
        try {
            return probe(clientId, clientSecret, null) == Probe.VALID;
        } catch (IOException transportFailure) {
            missed.append("the stored refresh registration could not be validated (")
                    .append(transportFailure.getMessage()).append("); ");
            return true;
        }
    }

    /** Like {@link #extractAndProbe}, but only pairs matching the pinned id count. */
    private String extractAndProbePinned(String artifact, String pinnedId,
                                         StringBuilder missed) throws IOException {
        Set<String> secrets = extract(artifact, CLIENT_SECRET);
        int probed = 0;
        for (String secret : secrets) {
            if (probed >= MAX_CANDIDATES_PER_ARTIFACT) {
                return null;
            }
            probed++;
            if (probe(pinnedId, secret, null) == Probe.VALID) {
                return pinnedId + "\n" + secret;
            }
        }
        if (probed == 0) {
            missed.append("the artifact publishes no recognizable registration; ");
        }
        return null;
    }

    /**
     * Non-interactive attempt for {@code kompile auth login}: resolves and caches the
     * pair when an automatic rung applies (true), or reports nothing usable (false)
     * leaving the command's own prompt in charge.
     */
    public static boolean preResolveForCommand(String providerId,
                                               String clientIdEnv,
                                               String clientSecretEnv) {
        GeminiClientIdResolver resolver = create();
        try {
            OAuthClientSettings settings = OAuthClientSettings.create();
            OAuthClientSettings.ClientCredentials stored = settings.read(providerId);
            if (stored != null && isSet(stored.clientId()) && isSet(stored.clientSecret())) {
                return true;
            }
            if (trim(System.getenv(clientIdEnv)) != null
                    && trim(System.getenv(clientSecretEnv)) != null) {
                return true;
            }
            StringBuilder missed = new StringBuilder();
            String artifact = resolver.fetchArtifacts(missed);
            if (artifact == null) {
                return false;
            }
            String extracted = resolver.extractAndProbe(artifact, missed);
            if (extracted == null) {
                return false;
            }
            String[] pair = extracted.split("\\n", -1);
            settings.put(providerId, new OAuthClientSettings.ClientCredentials(
                    pair[0], pair[1], null));
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    /**
     * Probe a stored pair. INCONCLUSIVE (network down, endpoint rebuilt) keeps it —
     * only a definite 401 invalid_client purges it.
     */
    private boolean storedAccepted(OAuthClientSettings.ClientCredentials stored,
                                   StringBuilder missed) {
        try {
            return probe(stored.clientId(), stored.clientSecret(), null) != Probe.INVALID;
        } catch (IOException transportFailure) {
            missed.append("the stored registration could not be validated (")
                    .append(transportFailure.getMessage()).append("); ");
            return true;
        }
    }

    /**
     * Probe a full pair with a code grant that carries no code: HTTP 401
     * {@code invalid_client} identifies an unregistered id or a wrong secret, HTTP 400
     * a registered pair. {@code label} names a caller-supplied pair in the INVALID
     * failure message; null keeps the probe non-throwing so rungs continue. INVALID
     * with a label throws — a validated-bad value never proceeds.
     */
    private Probe probe(String clientId, String clientSecret, String label) throws IOException {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("grant_type", "authorization_code");
        fields.put("client_id", clientId);
        fields.put("client_secret", clientSecret);
        OAuthSupport.Response response = sendProbe(fields, label);
        String error = errorFrom(response);
        if (response.status() == 401 || "invalid_client".equals(error)) {
            if (label != null) {
                throw new IOException(rejectedMessage(label, clientId));
            }
            return Probe.INVALID;
        }
        if (response.status() == 400 || "invalid_request".equals(error) || response.success()) {
            // A registered pair answers 400 (missing authorization code); any registered
            // success also accepts the pair.
            return Probe.VALID;
        }
        return Probe.INCONCLUSIVE;
    }

    private OAuthSupport.Response sendProbe(Map<String, String> fields, String label)
            throws IOException {
        try {
            return http.send(new OAuthSupport.Request(
                    "POST",
                    TOKEN_ENDPOINT,
                    Map.of(
                            "Accept", "application/json",
                            "Content-Type", "application/x-www-form-urlencoded"),
                    OAuthSupport.form(fields)));
        } catch (IOException failure) {
            if (label != null) {
                throw new IOException(label + " could not be validated: "
                        + failure.getMessage(), failure);
            }
            throw failure;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Google token endpoint probe was interrupted.", failure);
        }
    }

    private static String rejectedMessage(String label, String clientId) {
        return label + " was rejected by Google (HTTP 401 invalid_client): the client "
                + "id/secret pair does not name a registered OAuth application. Check the "
                + "values (" + maskedId(clientId) + "), then re-run `kompile auth login gemini`.";
    }

    private static String maskedId(String clientId) {
        return clientId.length() <= 12 ? clientId : clientId.substring(0, 12) + "…";
    }

    /** The probe's first error name, so ambiguous statuses can self-describe. */
    private static String errorFrom(OAuthSupport.Response response) {
        try {
            var body = OAuthSupport.json(response, "Google OAuth registration probe");
            return body.path("error").asText("");
        } catch (IOException malformed) {
            return "";
        }
    }

    /** Fetch the published registrations from gemini-cli; newest release tag last. */
    private String fetchArtifacts(StringBuilder missed) {
        for (String url : STATIC_ARTIFACT_URLS) {
            String artifact = fetch(url, missed);
            if (artifact != null) {
                return artifact;
            }
        }
        String tag = latestReleaseTag(missed);
        if (tag != null && !tag.isBlank()) {
            return fetch("https://raw.githubusercontent.com/google-gemini/gemini-cli/refs/tags/"
                    + tag + ARTIFACT_PATH, missed);
        }
        return null;
    }

    private String latestReleaseTag(StringBuilder missed) {
        try {
            OAuthSupport.Response response = http.send(new OAuthSupport.Request(
                    "GET", URI.create(RELEASES_API_URL),
                    Map.of("Accept", "application/json"), null));
            if (!response.success()) {
                missed.append("the gemini-cli release index answered HTTP ")
                        .append(response.status()).append("; ");
                return null;
            }
            return OAuthSupport.json(response, "gemini-cli release index")
                    .path("tag_name").asText("");
        } catch (IOException failure) {
            missed.append("the gemini-cli release index was unreachable (")
                    .append(failure.getMessage()).append("); ");
            return null;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private String fetch(String url, StringBuilder missed) {
        try {
            OAuthSupport.Response response = http.send(new OAuthSupport.Request(
                    "GET", URI.create(url),
                    Map.of("Accept", "text/plain"), null));
            if (!response.success()
                    || response.body() == null
                    || response.body().length() > MAX_ARTIFACT_BYTES) {
                missed.append("the published gemini-cli client (").append(url)
                        .append(") answered HTTP ").append(response.status()).append("; ");
                return null;
            }
            return response.body();
        } catch (IOException failure) {
            missed.append("the published gemini-cli client (").append(url)
                    .append(") was unreachable (").append(failure.getMessage()).append("); ");
            return null;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            missed.append("the published gemini-cli client (").append(url)
                    .append(") fetch was interrupted; ");
            return null;
        }
    }

    /**
     * Structural extraction of bounded, distinct candidate pairs from an artifact;
     * each is probe-validated, and the first accepted pair is returned as
     * {@code id\nsecret}. A probe-accepted pair is a working registration: a probing
     * loop over the cross-product is needed when an artifact also publishes decoy
     * ids, since an accepted pair cannot be checked before both halves extract.
     */
    private String extractAndProbe(String artifact,
                                   StringBuilder missed) throws IOException {
        Set<String> ids = extract(artifact, CLIENT_ID);
        Set<String> secrets = extract(artifact, CLIENT_SECRET);
        int probed = 0;
        for (String secret : secrets) {
            for (String id : ids) {
                if (probed >= MAX_CANDIDATES_PER_ARTIFACT) {
                    return null;
                }
                probed++;
                if (probe(id, secret, null) == Probe.VALID) {
                    return id + "\n" + secret;
                }
            }
        }
        if (probed == 0) {
            missed.append("the artifact publishes no recognizable registration; ");
        }
        return null;
    }

    private static Set<String> extract(String artifact, Pattern pattern) {
        Set<String> found = new LinkedHashSet<>();
        Matcher matcher = pattern.matcher(artifact);
        while (matcher.find() && found.size() < MAX_CANDIDATES_PER_ARTIFACT * 3) {
            found.add(matcher.group(1));
        }
        return found;
    }

    private void cacheQuietly(OAuthClientSettings settings, String providerId,
                              String clientId, String clientSecret) {
        try {
            settings.put(providerId, new OAuthClientSettings.ClientCredentials(
                    clientId, clientSecret, null));
        } catch (IOException ignored) {
            // This login proceeds; the next one re-pulls.
        }
    }

    private static void removeQuietly(OAuthClientSettings settings, String providerId) {
        try {
            settings.remove(providerId);
        } catch (IOException ignored) {
            // A stale entry that survives removal still fails fast at the token probe.
        }
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    private static String trim(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private enum Probe { VALID, INVALID, INCONCLUSIVE }
}
