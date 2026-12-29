/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Pure-Java RFC 8555 ACME v2 DNS-01 certificate manager for Let's Encrypt (zero external binaries).
 *
 * <p>DNS-01 proves domain control via a temporary {@code _acme-challenge.<domain>} TXT record,
 * so it issues real, browser-trusted Let's Encrypt certificates for private LAN ({@code 192.168.x.x})
 * and Tailscale ({@code 100.x.x.x}) servers without exposing port 80/443 to the internet and without
 * installing any local Root CA on client devices (Windows, Linux, macOS, iOS, Android, Chrome,
 * Firefox, Safari).</p>
 *
 * <p>Supported DNS-01 providers:
 * <ul>
 *   <li>{@code cloudflare}: Cloudflare DNS API v4 (token via {@code CLOUDFLARE_API_TOKEN} / {@code KOMPILE_ACME_CF_TOKEN}).</li>
 *   <li>{@code cmd}: External command hook ({@code <cmd> present <fqdn> <value>} and {@code <cmd> cleanup <fqdn> <value>}).</li>
 * </ul>
 * </p>
 */
public final class AcmeDns01CertificateManager {

    public static final String LETS_ENCRYPT_PROD_DIRECTORY = "https://acme-v02.api.letsencrypt.org/directory";
    public static final String LETS_ENCRYPT_STAGING_DIRECTORY = "https://acme-staging-v02.api.letsencrypt.org/directory";
    public static final String ACME_KEYSTORE_FILENAME = "kompile-web-acme.p12";
    public static final String ACME_ACCOUNT_KEY_FILENAME = "acme-account.key";
    public static final String ACME_CONFIG_FILENAME = "acme-config.json";
    public static final long RENEW_WITHIN_DAYS = 30L;

    private static final String CLOUDFLARE_API_BASE = "https://api.cloudflare.com/client/v4";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64U = Base64.getUrlEncoder().withoutPadding();

    private AcmeDns01CertificateManager() {
    }

    public record AcmeRequest(
            String domain,
            String email,
            String dnsProvider,
            String cloudflareToken,
            String dnsHookCommand,
            boolean staging,
            String directoryUrlOverride,
            int propagationWaitSeconds) {

        public String effectiveDirectoryUrl() {
            if (directoryUrlOverride != null && !directoryUrlOverride.isBlank()) {
                return directoryUrlOverride.trim();
            }
            return staging ? LETS_ENCRYPT_STAGING_DIRECTORY : LETS_ENCRYPT_PROD_DIRECTORY;
        }
    }

    public record AcmeSavedConfig(
            String domain,
            String email,
            String dnsProvider,
            String dnsHookCommand,
            boolean staging,
            String directoryUrl) {
    }

    /** Pluggable DNS-01 TXT challenge publisher (Cloudflare API, CLI hook, or test double). */
    public interface Dns01Solver {
        void present(String fqdn, String txtValue) throws IOException;

        void cleanup(String fqdn, String txtValue) throws IOException;
    }

    public static Path acmeKeystorePath(Path homeDir) {
        return WebTlsKeystoreManager.certsDir(homeDir).resolve(ACME_KEYSTORE_FILENAME);
    }

    public static Path acmeConfigPath(Path homeDir) {
        return WebTlsKeystoreManager.certsDir(homeDir).resolve(ACME_CONFIG_FILENAME);
    }

    /** Read saved ACME config if previously configured on this host, or {@code null}. */
    public static AcmeSavedConfig loadSavedConfig(Path homeDir) {
        if (homeDir == null) {
            return null;
        }
        Path cfg = acmeConfigPath(homeDir);
        if (!Files.isRegularFile(cfg)) {
            return null;
        }
        try {
            JsonNode n = MAPPER.readTree(cfg.toFile());
            String domain = n.path("domain").asText("").trim();
            if (domain.isEmpty()) {
                return null;
            }
            return new AcmeSavedConfig(
                    domain,
                    n.path("email").asText("").trim(),
                    n.path("dnsProvider").asText("cloudflare").trim(),
                    n.path("dnsHookCommand").asText("").trim(),
                    n.path("staging").asBoolean(false),
                    n.path("directoryUrl").asText("").trim());
        } catch (IOException ignored) {
            return null;
        }
    }

    /**
     * Return a valid cached ACME PKCS#12 keystore if present and not within {@link #RENEW_WITHIN_DAYS}
     * of expiration for {@code expectedDomain} (or any domain if {@code expectedDomain} is null/blank).
     */
    public static WebTlsKeystoreManager.WebTlsConfig loadValidCachedAcmeCert(Path homeDir, String expectedDomain) {
        Path ks = acmeKeystorePath(homeDir);
        if (!Files.isRegularFile(ks)) {
            return null;
        }
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (var in = Files.newInputStream(ks)) {
                store.load(in, WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD.toCharArray());
            }
            Certificate cert = store.getCertificate(WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS);
            if (!(cert instanceof X509Certificate x509)) {
                return null;
            }
            Instant now = Instant.now();
            Instant renewCutoff = now.plus(Duration.ofDays(RENEW_WITHIN_DAYS));
            if (x509.getNotAfter().toInstant().isBefore(renewCutoff)) {
                return null;
            }
            String primaryHost = extractPrimaryDnsName(x509);
            if (expectedDomain != null && !expectedDomain.isBlank()
                    && !matchesDomain(x509, expectedDomain.trim())) {
                return null;
            }
            return new WebTlsKeystoreManager.WebTlsConfig(
                    ks,
                    WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD,
                    WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS,
                    primaryHost != null ? primaryHost : expectedDomain,
                    false,
                    WebTlsKeystoreManager.TlsMode.ACME_LETS_ENCRYPT,
                    null,
                    null);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Ensure a valid Let's Encrypt certificate exists for {@code request.domain()}, reusing a healthy
     * cached certificate or minting/renewing via ACME v2 DNS-01.
     */
    public static WebTlsKeystoreManager.WebTlsConfig ensureAcmeCertificate(
            Path homeDir,
            AcmeRequest request,
            boolean forceRenew) throws IOException {
        Objects.requireNonNull(homeDir, "homeDir");
        Objects.requireNonNull(request, "request");
        String domain = request.domain() == null ? "" : request.domain().trim().toLowerCase(Locale.ROOT);
        if (domain.isEmpty()) {
            throw new IOException("--acme-domain is required");
        }
        if (!forceRenew) {
            WebTlsKeystoreManager.WebTlsConfig cached = loadValidCachedAcmeCert(homeDir, domain);
            if (cached != null) {
                return cached;
            }
        }
        Dns01Solver solver = resolveSolver(request);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
        return obtainCertificate(homeDir, request, solver, http);
    }

    /** Core ACME v2 DNS-01 issuance flow (package-accessible for deterministic mock-server unit tests). */
    public static WebTlsKeystoreManager.WebTlsConfig obtainCertificate(
            Path homeDir,
            AcmeRequest request,
            Dns01Solver solver,
            HttpClient http) throws IOException {
        String domain = request.domain().trim().toLowerCase(Locale.ROOT);
        Path certsDir = WebTlsKeystoreManager.certsDir(homeDir);
        Files.createDirectories(certsDir);

        try {
            KeyPair accountKey = loadOrCreateEcAccountKey(certsDir.resolve(ACME_ACCOUNT_KEY_FILENAME));
            Map<String, Object> jwk = ecPublicKeyToJwk((ECPublicKey) accountKey.getPublic());
            String jwkThumbprint = computeJwkThumbprint(jwk);

            // 1. Fetch ACME directory
            JsonNode dir = getJson(http, request.effectiveDirectoryUrl());
            String newNonceUrl = requireText(dir, "newNonce");
            String newAccountUrl = requireText(dir, "newAccount");
            String newOrderUrl = requireText(dir, "newOrder");
            String[] nonce = new String[]{fetchNonce(http, newNonceUrl)};

            // 2. Register or locate ACME account
            ObjectNode acctPayload = MAPPER.createObjectNode();
            acctPayload.put("termsOfServiceAgreed", true);
            if (request.email() != null && !request.email().isBlank()) {
                ArrayNode contact = acctPayload.putArray("contact");
                contact.add("mailto:" + request.email().trim());
            }
            AcmeResponse acctResp = postSigned(http, newAccountUrl, acctPayload, accountKey, jwk, null, nonce, newNonceUrl);
            if (acctResp.status() != 200 && acctResp.status() != 201) {
                throw new IOException("ACME newAccount failed (HTTP " + acctResp.status() + "): " + acctResp.body());
            }
            String accountKid = acctResp.location();
            if (accountKid == null || accountKid.isBlank()) {
                throw new IOException("ACME newAccount response missing Location header");
            }

            // 3. Create order for the requested domain
            ObjectNode orderPayload = MAPPER.createObjectNode();
            ArrayNode identifiers = orderPayload.putArray("identifiers");
            ObjectNode ident = identifiers.addObject();
            ident.put("type", "dns");
            ident.put("value", domain);

            AcmeResponse orderResp = postSigned(http, newOrderUrl, orderPayload, accountKey, null, accountKid, nonce, newNonceUrl);
            if (orderResp.status() != 201 && orderResp.status() != 200) {
                throw new IOException("ACME newOrder failed (HTTP " + orderResp.status() + "): " + orderResp.body());
            }
            String orderUrl = orderResp.location();
            JsonNode orderJson = MAPPER.readTree(orderResp.body());
            String finalizeUrl = requireText(orderJson, "finalize");
            JsonNode authzUrls = orderJson.path("authorizations");
            if (!authzUrls.isArray() || authzUrls.isEmpty()) {
                throw new IOException("ACME order returned no authorizations");
            }

            // 4. Complete DNS-01 challenge for each authorization
            for (JsonNode authzNode : authzUrls) {
                String authzUrl = authzNode.asText();
                AcmeResponse authzResp = postSigned(http, authzUrl, null, accountKey, null, accountKid, nonce, newNonceUrl);
                JsonNode authz = MAPPER.readTree(authzResp.body());
                if ("valid".equalsIgnoreCase(authz.path("status").asText())) {
                    continue;
                }
                String identVal = authz.path("identifier").path("value").asText(domain);
                String challengeHost = identVal.startsWith("*.") ? identVal.substring(2) : identVal;
                String fqdn = "_acme-challenge." + challengeHost;

                JsonNode dnsChallenge = null;
                for (JsonNode ch : authz.path("challenges")) {
                    if ("dns-01".equals(ch.path("type").asText())) {
                        dnsChallenge = ch;
                        break;
                    }
                }
                if (dnsChallenge == null) {
                    throw new IOException("ACME server did not offer a dns-01 challenge for " + identVal);
                }
                String challengeUrl = requireText(dnsChallenge, "url");
                String token = requireText(dnsChallenge, "token");
                String txtValue = computeDns01TxtValue(token, jwkThumbprint);

                solver.present(fqdn, txtValue);
                try {
                    if (request.propagationWaitSeconds() > 0) {
                        Thread.sleep(request.propagationWaitSeconds() * 1000L);
                    }
                    AcmeResponse trig = postSigned(http, challengeUrl, MAPPER.createObjectNode(),
                            accountKey, null, accountKid, nonce, newNonceUrl);
                    if (trig.status() < 200 || trig.status() >= 300) {
                        throw new IOException("ACME dns-01 trigger failed (HTTP " + trig.status() + "): " + trig.body());
                    }
                    pollUntilStatus(http, authzUrl, "valid", accountKey, accountKid, nonce, newNonceUrl, 45);
                } finally {
                    try {
                        solver.cleanup(fqdn, txtValue);
                    } catch (IOException ignored) {
                        // Best-effort TXT cleanup.
                    }
                }
            }

            // 5. Generate domain RSA-2048 keypair + PKCS#10 DER CSR and finalize order
            KeyPairGenerator rsaGen = KeyPairGenerator.getInstance("RSA");
            rsaGen.initialize(2048);
            KeyPair domainKeyPair = rsaGen.generateKeyPair();
            byte[] csrDer = buildPkcs10CsrDer(domain, domainKeyPair);

            ObjectNode finalizePayload = MAPPER.createObjectNode();
            finalizePayload.put("csr", B64U.encodeToString(csrDer));
            AcmeResponse finResp = postSigned(http, finalizeUrl, finalizePayload,
                    accountKey, null, accountKid, nonce, newNonceUrl);
            if (finResp.status() < 200 || finResp.status() >= 300) {
                throw new IOException("ACME finalize failed (HTTP " + finResp.status() + "): " + finResp.body());
            }
            JsonNode finalOrder = MAPPER.readTree(finResp.body());
            if (!"valid".equalsIgnoreCase(finalOrder.path("status").asText()) && orderUrl != null && !orderUrl.isBlank()) {
                finalOrder = pollUntilStatus(http, orderUrl, "valid", accountKey, accountKid, nonce, newNonceUrl, 30);
            }
            String certUrl = requireText(finalOrder, "certificate");

            // 6. Download fullchain PEM and persist PKCS#12 keystore + config
            AcmeResponse certResp = postSigned(http, certUrl, null, accountKey, null, accountKid, nonce, newNonceUrl);
            if (certResp.status() < 200 || certResp.status() >= 300) {
                throw new IOException("ACME certificate download failed (HTTP " + certResp.status() + "): " + certResp.body());
            }
            List<X509Certificate> chain = parsePemCertificates(certResp.body());
            if (chain.isEmpty()) {
                throw new IOException("ACME certificate response contained no X.509 certificates");
            }

            Path keystorePath = acmeKeystorePath(homeDir);
            writePkcs12Keystore(keystorePath, domainKeyPair.getPrivate(), chain);
            saveAcmeConfig(homeDir, request);

            return new WebTlsKeystoreManager.WebTlsConfig(
                    keystorePath,
                    WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD,
                    WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS,
                    domain.startsWith("*.") ? domain.substring(2) : domain,
                    false,
                    WebTlsKeystoreManager.TlsMode.ACME_LETS_ENCRYPT,
                    null,
                    null);
        } catch (GeneralSecurityException e) {
            throw new IOException("ACME cryptographic operation failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("ACME issuance interrupted", e);
        }
    }

    /** Compute the RFC 8555 DNS-01 TXT record value: {@code base64url(SHA-256(token + "." + jwkThumbprint))}. */
    public static String computeDns01TxtValue(String token, String jwkThumbprint) throws GeneralSecurityException {
        String keyAuth = token + "." + jwkThumbprint;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(keyAuth.getBytes(StandardCharsets.US_ASCII));
        return B64U.encodeToString(digest);
    }

    /** Compute the RFC 7638 JWK SHA-256 thumbprint for an EC P-256 public key. */
    public static String computeJwkThumbprint(Map<String, Object> jwk) throws GeneralSecurityException {
        String canonical = "{\"crv\":\"" + jwk.get("crv")
                + "\",\"kty\":\"" + jwk.get("kty")
                + "\",\"x\":\"" + jwk.get("x")
                + "\",\"y\":\"" + jwk.get("y") + "\"}";
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        return B64U.encodeToString(digest);
    }

    private static Dns01Solver resolveSolver(AcmeRequest request) throws IOException {
        String provider = request.dnsProvider() == null ? "cloudflare" : request.dnsProvider().trim().toLowerCase(Locale.ROOT);
        if ("cmd".equals(provider) || "hook".equals(provider)
                || (request.dnsHookCommand() != null && !request.dnsHookCommand().isBlank())) {
            String cmd = request.dnsHookCommand();
            if (cmd == null || cmd.isBlank()) {
                throw new IOException("--acme-dns-cmd is required when --acme-dns=cmd");
            }
            return new CommandHookDnsSolver(cmd.trim());
        }
        if ("cloudflare".equals(provider) || "cf".equals(provider)) {
            String token = request.cloudflareToken();
            if (token == null || token.isBlank()) {
                token = System.getenv("KOMPILE_ACME_CF_TOKEN");
            }
            if (token == null || token.isBlank()) {
                token = System.getenv("CLOUDFLARE_API_TOKEN");
            }
            if (token == null || token.isBlank()) {
                throw new IOException("Cloudflare DNS-01 requires a Cloudflare API token with Zone:DNS:Edit permission. "
                        + "Set CLOUDFLARE_API_TOKEN (or KOMPILE_ACME_CF_TOKEN) or pass --acme-dns-cmd <hook>.");
            }
            return new CloudflareDns01Solver(token.trim());
        }
        throw new IOException("Unsupported --acme-dns provider '" + provider + "'. Supported: cloudflare, cmd");
    }

    /** Cloudflare API v4 DNS-01 TXT solver. */
    static final class CloudflareDns01Solver implements Dns01Solver {
        private final String apiToken;
        private final HttpClient http;
        private final Map<String, String[]> createdRecords = new LinkedHashMap<>();

        CloudflareDns01Solver(String apiToken) {
            this.apiToken = apiToken;
            this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        }

        @Override
        public void present(String fqdn, String txtValue) throws IOException {
            String zoneId = findZoneId(fqdn);
            ObjectNode body = MAPPER.createObjectNode();
            body.put("type", "TXT");
            body.put("name", fqdn);
            body.put("content", txtValue);
            body.put("ttl", 60);
            JsonNode resp = cfRequest("POST", "/zones/" + zoneId + "/dns_records", body.toString());
            String recordId = resp.path("result").path("id").asText("");
            if (!recordId.isEmpty()) {
                createdRecords.put(fqdn + "|" + txtValue, new String[]{zoneId, recordId});
            }
        }

        @Override
        public void cleanup(String fqdn, String txtValue) throws IOException {
            String[] rec = createdRecords.remove(fqdn + "|" + txtValue);
            if (rec != null && rec.length == 2) {
                cfRequest("DELETE", "/zones/" + rec[0] + "/dns_records/" + rec[1], null);
            }
        }

        private String findZoneId(String fqdn) throws IOException {
            String candidate = fqdn;
            while (candidate.contains(".")) {
                String encoded = URLEncoder.encode(candidate, StandardCharsets.UTF_8);
                JsonNode resp = cfRequest("GET", "/zones?name=" + encoded + "&status=active", null);
                JsonNode results = resp.path("result");
                if (results.isArray() && !results.isEmpty()) {
                    String id = results.get(0).path("id").asText("");
                    if (!id.isEmpty()) {
                        return id;
                    }
                }
                int dot = candidate.indexOf('.');
                candidate = candidate.substring(dot + 1);
            }
            throw new IOException("No active Cloudflare DNS zone found for " + fqdn);
        }

        private JsonNode cfRequest(String method, String path, String jsonBody) throws IOException {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(CLOUDFLARE_API_BASE + path))
                        .header("Authorization", "Bearer " + apiToken)
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(20));
                if ("POST".equals(method)) {
                    b.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
                } else if ("DELETE".equals(method)) {
                    b.DELETE();
                } else {
                    b.GET();
                }
                HttpResponse<String> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                JsonNode node = MAPPER.readTree(resp.body());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300 || !node.path("success").asBoolean(false)) {
                    throw new IOException("Cloudflare API " + method + " " + path + " failed (HTTP "
                            + resp.statusCode() + "): " + resp.body());
                }
                return node;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Cloudflare API request interrupted", e);
            }
        }
    }

    /** External CLI hook DNS-01 solver: invokes {@code <cmd> present|cleanup <fqdn> <txtValue>}. */
    static final class CommandHookDnsSolver implements Dns01Solver {
        private final String command;

        CommandHookDnsSolver(String command) {
            this.command = command;
        }

        @Override
        public void present(String fqdn, String txtValue) throws IOException {
            runHook("present", fqdn, txtValue);
        }

        @Override
        public void cleanup(String fqdn, String txtValue) throws IOException {
            runHook("cleanup", fqdn, txtValue);
        }

        private void runHook(String action, String fqdn, String txtValue) throws IOException {
            try {
                Process p = new ProcessBuilder(command, action, fqdn, txtValue)
                        .redirectErrorStream(true)
                        .start();
                String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                boolean done = p.waitFor(60, TimeUnit.SECONDS);
                if (!done) {
                    p.destroyForcibly();
                    throw new IOException("DNS-01 hook timed out during " + action + " for " + fqdn);
                }
                if (p.exitValue() != 0) {
                    throw new IOException("DNS-01 hook failed (exit " + p.exitValue() + ") during "
                            + action + " for " + fqdn + ": " + out);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("DNS-01 hook interrupted", e);
            }
        }
    }

    private record AcmeResponse(int status, String body, String location, String replayNonce) {
    }

    private static JsonNode getJson(HttpClient http, String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).GET().timeout(Duration.ofSeconds(20)).build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GET " + url + " failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        return MAPPER.readTree(resp.body());
    }

    private static String fetchNonce(HttpClient http, String newNonceUrl) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(newNonceUrl))
                .method("HEAD", HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(20))
                .build();
        HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
        return resp.headers().firstValue("Replay-Nonce")
                .orElseThrow(() -> new IOException("ACME newNonce did not return Replay-Nonce header"));
    }

    private static AcmeResponse postSigned(
            HttpClient http,
            String url,
            ObjectNode payload,
            KeyPair accountKey,
            Map<String, Object> jwk,
            String kid,
            String[] nonceBox,
            String newNonceUrl) throws IOException, GeneralSecurityException, InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            String activeNonce = nonceBox[0];
            if (activeNonce == null || activeNonce.isBlank()) {
                activeNonce = fetchNonce(http, newNonceUrl);
            }
            Map<String, Object> protectedMap = new LinkedHashMap<>();
            protectedMap.put("alg", "ES256");
            protectedMap.put("nonce", activeNonce);
            protectedMap.put("url", url);
            if (kid != null) {
                protectedMap.put("kid", kid);
            } else {
                protectedMap.put("jwk", jwk);
            }
            String protectedB64 = B64U.encodeToString(MAPPER.writeValueAsBytes(protectedMap));
            String payloadB64 = payload == null ? "" : B64U.encodeToString(MAPPER.writeValueAsBytes(payload));
            byte[] signingInput = (protectedB64 + "." + payloadB64).getBytes(StandardCharsets.US_ASCII);
            byte[] sigDer = signEs256Der(accountKey.getPrivate(), signingInput);
            byte[] sigRaw = derEcdsaToRaw64(sigDer);

            ObjectNode jws = MAPPER.createObjectNode();
            jws.put("protected", protectedB64);
            jws.put("payload", payloadB64);
            jws.put("signature", B64U.encodeToString(sigRaw));

            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/jose+json")
                    .POST(HttpRequest.BodyPublishers.ofString(jws.toString(), StandardCharsets.UTF_8))
                    .timeout(Duration.ofSeconds(30))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String nextNonce = resp.headers().firstValue("Replay-Nonce").orElse(null);
            if (nextNonce != null && !nextNonce.isBlank()) {
                nonceBox[0] = nextNonce;
            }
            if (resp.statusCode() == 400 && resp.body() != null && resp.body().contains("badNonce") && attempt == 0) {
                if (nextNonce == null || nextNonce.isBlank()) {
                    nonceBox[0] = fetchNonce(http, newNonceUrl);
                }
                continue;
            }
            return new AcmeResponse(
                    resp.statusCode(),
                    resp.body() == null ? "" : resp.body(),
                    resp.headers().firstValue("Location").orElse(null),
                    nextNonce);
        }
        throw new IOException("ACME request exhausted badNonce retries for " + url);
    }

    private static JsonNode pollUntilStatus(
            HttpClient http,
            String url,
            String expectedStatus,
            KeyPair accountKey,
            String kid,
            String[] nonceBox,
            String newNonceUrl,
            int maxPolls) throws IOException, GeneralSecurityException, InterruptedException {
        for (int i = 0; i < maxPolls; i++) {
            AcmeResponse resp = postSigned(http, url, null, accountKey, null, kid, nonceBox, newNonceUrl);
            JsonNode node = MAPPER.readTree(resp.body());
            String status = node.path("status").asText("");
            if (expectedStatus.equalsIgnoreCase(status)) {
                return node;
            }
            if ("invalid".equalsIgnoreCase(status)) {
                throw new IOException("ACME validation failed for " + url + ": " + resp.body());
            }
            Thread.sleep(2_000L);
        }
        throw new IOException("Timed out waiting for ACME status '" + expectedStatus + "' at " + url);
    }

    private static KeyPair loadOrCreateEcAccountKey(Path keyPath) throws IOException, GeneralSecurityException {
        if (Files.isRegularFile(keyPath)) {
            String pem = Files.readString(keyPath, StandardCharsets.UTF_8);
            byte[] der = decodePemBlock(pem);
            KeyFactory kf = KeyFactory.getInstance("EC");
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(der));
            // Re-derive public key is non-trivial without BC; store account keypair via PKCS12 or regenerate only if missing pub.
            Path pubPath = keyPath.resolveSibling(keyPath.getFileName() + ".pub");
            if (Files.isRegularFile(pubPath)) {
                byte[] pubDer = decodePemBlock(Files.readString(pubPath, StandardCharsets.UTF_8));
                var pub = kf.generatePublic(new X509EncodedKeySpec(pubDer));
                return new KeyPair(pub, priv);
            }
        }
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair kp = kpg.generateKeyPair();
        Files.writeString(keyPath, encodePem("PRIVATE KEY", kp.getPrivate().getEncoded()), StandardCharsets.UTF_8);
        Path pubPath = keyPath.resolveSibling(keyPath.getFileName() + ".pub");
        Files.writeString(pubPath, encodePem("PUBLIC KEY", kp.getPublic().getEncoded()), StandardCharsets.UTF_8);
        restrictPosixOwnerOnly(keyPath);
        return kp;
    }

    private static Map<String, Object> ecPublicKeyToJwk(ECPublicKey pub) {
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "EC");
        jwk.put("crv", "P-256");
        jwk.put("x", B64U.encodeToString(toUnsigned32(pub.getW().getAffineX())));
        jwk.put("y", B64U.encodeToString(toUnsigned32(pub.getW().getAffineY())));
        return jwk;
    }

    private static byte[] toUnsigned32(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] out = new byte[32];
        if (raw.length == 32) {
            return raw;
        }
        if (raw.length > 32) {
            System.arraycopy(raw, raw.length - 32, out, 0, 32);
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.length, raw.length);
        }
        return out;
    }

    private static byte[] signEs256Der(PrivateKey key, byte[] data) throws GeneralSecurityException {
        Signature sig = Signature.getInstance("SHA256withECDSA");
        sig.initSign(key);
        sig.update(data);
        return sig.sign();
    }

    /** Convert ASN.1 DER ECDSA signature to RFC 7515 raw 64-byte (R || S) format for ES256. */
    static byte[] derEcdsaToRaw64(byte[] der) throws IOException {
        if (der.length < 8 || der[0] != 0x30) {
            throw new IOException("Invalid DER ECDSA signature");
        }
        int offset = 2;
        if ((der[1] & 0x80) != 0) {
            offset += (der[1] & 0x7f);
        }
        if (der[offset] != 0x02) {
            throw new IOException("Invalid DER ECDSA R integer tag");
        }
        int rLen = der[offset + 1] & 0xff;
        byte[] rBytes = new byte[rLen];
        System.arraycopy(der, offset + 2, rBytes, 0, rLen);
        offset += 2 + rLen;
        if (der[offset] != 0x02) {
            throw new IOException("Invalid DER ECDSA S integer tag");
        }
        int sLen = der[offset + 1] & 0xff;
        byte[] sBytes = new byte[sLen];
        System.arraycopy(der, offset + 2, sBytes, 0, sLen);

        byte[] out = new byte[64];
        byte[] r32 = toUnsigned32(new BigInteger(1, rBytes));
        byte[] s32 = toUnsigned32(new BigInteger(1, sBytes));
        System.arraycopy(r32, 0, out, 0, 32);
        System.arraycopy(s32, 0, out, 32, 32);
        return out;
    }

    /**
     * Build a standards-compliant RFC 2986 PKCS#10 DER CSR for {@code domain} signed with
     * {@code SHA256withRSA}, including the SubjectAlternativeName (dNSName) extension request.
     */
    public static byte[] buildPkcs10CsrDer(String domain, KeyPair keyPair) throws GeneralSecurityException, IOException {
        // CN = domain
        byte[] cnOid = derOid(new int[]{2, 5, 4, 3});
        byte[] cnVal = derTag(0x0C, domain.getBytes(StandardCharsets.UTF_8)); // UTF8String
        byte[] rdn = derTag(0x31, derSeq(concat(cnOid, cnVal)));
        byte[] subject = derSeq(rdn);

        // ExtensionRequest attribute (1.2.840.113549.1.9.14) -> SAN extension (2.5.29.17) -> dNSName [2]
        byte[] dnsName = derTag(0x82, domain.getBytes(StandardCharsets.US_ASCII));
        byte[] generalNames = derSeq(dnsName);
        byte[] sanExt = derSeq(concat(derOid(new int[]{2, 5, 29, 17}), derTag(0x04, generalNames)));
        byte[] extSeq = derSeq(sanExt);
        byte[] extReqAttr = derSeq(concat(derOid(new int[]{1, 2, 840, 113549, 1, 9, 14}), derTag(0x31, extSeq)));
        byte[] attrs = derTag(0xA0, extReqAttr);

        // CertificationRequestInfo: version(0), subject, subjectPKInfo, attributes[0]
        byte[] version = derTag(0x02, new byte[]{0x00});
        byte[] spki = keyPair.getPublic().getEncoded();
        byte[] cri = derSeq(concat(version, subject, spki, attrs));

        // SignatureAlgorithm: sha256WithRSAEncryption (1.2.840.113549.1.1.11) + NULL
        byte[] sigAlg = derSeq(concat(derOid(new int[]{1, 2, 840, 113549, 1, 1, 11}), new byte[]{0x05, 0x00}));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(keyPair.getPrivate());
        sig.update(cri);
        byte[] sigBytes = sig.sign();
        byte[] sigBitString = derTag(0x03, concat(new byte[]{0x00}, sigBytes));

        return derSeq(concat(cri, sigAlg, sigBitString));
    }

    private static byte[] derSeq(byte[] content) {
        return derTag(0x30, content);
    }

    private static byte[] derTag(int tag, byte[] content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(content.length + 6);
        out.write(tag);
        int len = content.length;
        if (len < 128) {
            out.write(len);
        } else if (len < 256) {
            out.write(0x81);
            out.write(len);
        } else if (len < 65_536) {
            out.write(0x82);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        } else {
            out.write(0x83);
            out.write((len >> 16) & 0xff);
            out.write((len >> 8) & 0xff);
            out.write(len & 0xff);
        }
        out.writeBytes(content);
        return out.toByteArray();
    }

    private static byte[] derOid(int[] arcs) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int val = arcs[i];
            byte[] tmp = new byte[5];
            int idx = 4;
            tmp[idx--] = (byte) (val & 0x7f);
            val >>>= 7;
            while (val > 0) {
                tmp[idx--] = (byte) ((val & 0x7f) | 0x80);
                val >>>= 7;
            }
            body.write(tmp, idx + 1, 4 - idx);
        }
        return derTag(0x06, body.toByteArray());
    }

    private static byte[] concat(byte[]... arrays) {
        int total = 0;
        for (byte[] a : arrays) {
            total += a.length;
        }
        byte[] out = new byte[total];
        int pos = 0;
        for (byte[] a : arrays) {
            System.arraycopy(a, 0, out, pos, a.length);
            pos += a.length;
        }
        return out;
    }

    private static List<X509Certificate> parsePemCertificates(String pem) throws GeneralSecurityException {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        List<X509Certificate> list = new ArrayList<>();
        Collection<? extends Certificate> certs = cf.generateCertificates(
                new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        for (Certificate c : certs) {
            if (c instanceof X509Certificate x509) {
                list.add(x509);
            }
        }
        return list;
    }

    private static void writePkcs12Keystore(Path target, PrivateKey privateKey, List<X509Certificate> chain)
            throws IOException, GeneralSecurityException {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        char[] pass = WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD.toCharArray();
        ks.setKeyEntry(WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS, privateKey, pass, chain.toArray(new Certificate[0]));
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (var out = Files.newOutputStream(tmp)) {
            ks.store(out, pass);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        restrictPosixOwnerOnly(target);
    }

    private static void saveAcmeConfig(Path homeDir, AcmeRequest request) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("domain", request.domain().trim().toLowerCase(Locale.ROOT));
        if (request.email() != null && !request.email().isBlank()) {
            node.put("email", request.email().trim());
        }
        node.put("dnsProvider", request.dnsProvider() == null ? "cloudflare" : request.dnsProvider().trim());
        if (request.dnsHookCommand() != null && !request.dnsHookCommand().isBlank()) {
            node.put("dnsHookCommand", request.dnsHookCommand().trim());
        }
        node.put("staging", request.staging());
        node.put("directoryUrl", request.effectiveDirectoryUrl());
        Path cfg = acmeConfigPath(homeDir);
        Files.writeString(cfg, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node) + "\n", StandardCharsets.UTF_8);
        restrictPosixOwnerOnly(cfg);
    }

    private static String extractPrimaryDnsName(X509Certificate x509) {
        try {
            Collection<List<?>> sans = x509.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> entry : sans) {
                    if (entry.size() >= 2 && Integer.valueOf(2).equals(entry.get(0))) {
                        String dns = String.valueOf(entry.get(1));
                        return dns.startsWith("*.") ? dns.substring(2) : dns;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to subject CN.
        }
        return null;
    }

    private static boolean matchesDomain(X509Certificate x509, String expectedDomain) {
        String needle = expectedDomain.toLowerCase(Locale.ROOT);
        try {
            Collection<List<?>> sans = x509.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> entry : sans) {
                    if (entry.size() >= 2 && Integer.valueOf(2).equals(entry.get(0))) {
                        String dns = String.valueOf(entry.get(1)).toLowerCase(Locale.ROOT);
                        if (dns.equals(needle)) {
                            return true;
                        }
                        if (dns.startsWith("*.") && needle.endsWith(dns.substring(1))) {
                            return true;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static String encodePem(String label, byte[] der) {
        String b64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        return "-----BEGIN " + label + "-----\n" + b64 + "\n-----END " + label + "-----\n";
    }

    private static byte[] decodePemBlock(String pem) {
        String cleaned = pem.replaceAll("-----BEGIN [^-]+-----", "")
                .replaceAll("-----END [^-]+-----", "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(cleaned);
    }

    private static String requireText(JsonNode node, String field) throws IOException {
        String v = node.path(field).asText("").trim();
        if (v.isEmpty()) {
            throw new IOException("ACME JSON missing required field '" + field + "': " + node);
        }
        return v;
    }

    private static void restrictPosixOwnerOnly(Path path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows / non-POSIX filesystems
        }
    }
}
